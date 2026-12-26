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
        const layerPrev = root.querySelector("#category-scan-layer-prev");
        const layerNext = root.querySelector("#category-scan-layer-next");
        const layerMeta = root.querySelector("#category-scan-layer-meta");
        const scanOptionsBar = root.querySelector("#category-scan-options-bar");
        const recognitionResolvedPill = root.querySelector("#recognition-mode-resolved-pill");
        const recognitionRescanBtn = root.querySelector("#recognition-mode-rescan");
        const autoStandingToggle = root.querySelector("#category-scan-auto-standing");
        const boxPlacementToggle = root.querySelector("#category-scan-box-placement");
        const reachPill = root.querySelector("#category-scan-reach-pill");
        const boxPill = root.querySelector("#category-scan-box-pill");
        const boxWarningEl = root.querySelector("#category-scan-box-warning");
        const results = root.querySelector("#category-scan-results");
        const scanStorage = root.querySelector("#category-scan-storage");
        const tabsBar = root.querySelector("#category-workspace-tabs");
        const tabButtons = Array.from(root.querySelectorAll("#category-workspace-tabs [data-zone-tab]"));
        const tabPanels = {
            storage: root.querySelector("#zone-panel-storage"),
            rules: root.querySelector("#zone-panel-rules"),
            slice: root.querySelector("#zone-panel-slice")
        };
        const rulesTabBadge = root.querySelector("#zone-tab-rules-badge");
        const sliceTabBadge = root.querySelector("#zone-tab-slice-badge");
        const tabHintEl = root.querySelector("#zone-tab-hint");
        const overviewRefreshBtn = document.querySelector("#overview-refresh-markers");
        const overviewViewIssuesBtn = root.querySelector("#overview-view-issues");
        const overviewIssuesDrawer = root.querySelector("#overview-issues-drawer");
        const overviewIssuesClose = root.querySelector("#overview-issues-close");
        const classAdvToggle = root.querySelector("#classification-advanced-toggle");
        const classAdvPanel = root.querySelector("#classification-advanced-panel");
        const classOpenGroupsBtn = root.querySelector("#classification-open-layout-groups");
        const overallCard = root.querySelector("#category-region-overall-card");
        const overallSummaryCoords = root.querySelector("#overall-coords-summary");
        const overallSizeBadge = root.querySelector("#overall-size-badge");
        const overallEditToggle = root.querySelector("#overall-edit-toggle");
        const overallCornersEditor = root.querySelector("#overall-corners-editor");
        const canvasStage = root.querySelector("#category-scan-canvas-stage");
        const rulesPanel = root.querySelector("#category-scan-rules-panel");
        const rescanBtn = root.querySelector("#category-scan-rescan");
        const fullscreenBtn = root.querySelector("#category-scan-fullscreen");
        const fullscreenExitBtn = root.querySelector("#category-scan-fullscreen-exit");
        const fullscreenTitle = root.querySelector("#category-scan-fullscreen-title");
        const fullscreenSaveBtn = root.querySelector("#category-scan-fullscreen-save");
        const optionsRoot = root.querySelector(".category-options");
        const storageMethodRow = optionsRoot.querySelector('[data-category-select="storageMethod"]')
            ?.closest(".category-option-row");
        const storageDetailRows = [
            optionsRoot.querySelector("#category-per-item-row"),
            optionsRoot.querySelector("#category-bulk-ratio-row"),
            optionsRoot.querySelector("#category-refill-loose-row"),
            optionsRoot.querySelector("#category-refill-full-row"),
            optionsRoot.querySelector("#category-no-cache-row")
        ].filter(Boolean);
        const manualModeRows = [
            optionsRoot.querySelector('[data-category-select="recognitionMode"]')
                ?.closest(".category-option-row"),
            optionsRoot.querySelector("#category-unstackable-overflow-row")
        ].filter(Boolean);
        const positionRows = [
            optionsRoot.querySelector("#category-position-option-row"),
            optionsRoot.querySelector("#category-positions-panel")
        ].filter(Boolean);
        const bindingRuleRows = [
            optionsRoot.querySelector("#category-bindings-option-row"),
            optionsRoot.querySelector("#category-bindings-panel")
        ].filter(Boolean);
        const repeatRows = [
            optionsRoot.querySelector("#category-repeat-option-row"),
            optionsRoot.querySelector("#category-repeats-panel")
        ].filter(Boolean);
        const legacySupportRows = [
            optionsRoot.querySelector("#category-ignore-support")?.closest(".category-option-row"),
            optionsRoot.querySelector("#category-support-block-row")
        ].filter(Boolean);
        const recognitionAccordionRow = optionsRoot.querySelector("#category-recognition-expand");
        const recognitionAccordionPanel = optionsRoot.querySelector("#category-recognition-panel");
        const diagnostics = window.StowlingScanDiagnostics.mount(document.body, helpers.reveal);
        root.querySelector("#category-configuration-content").append(
            optionsRoot, root.querySelector(".category-binding-section"));

        function hostSectionRow(host, row) {
            if (!host || !row) return;
            const target = row.closest(".category-option-reveal") || row;
            if (target.parentElement !== host) host.append(target);
        }

        function mountGlobalSections() {
            const manualHost = root.querySelector("#classification-manual-mode-host");
            const posHost = root.querySelector("#classification-positions-host");
            const bindHost = root.querySelector("#classification-bindings-host");
            const repHost = root.querySelector("#classification-repeats-host");
            const legSupHost = root.querySelector("#classification-legacy-support-host");
            manualModeRows.forEach(row => hostSectionRow(manualHost, row));
            positionRows.forEach(row => hostSectionRow(posHost, row));
            bindingRuleRows.forEach(row => hostSectionRow(bindHost, row));
            repeatRows.forEach(row => hostSectionRow(repHost, row));
            legacySupportRows.forEach(row => hostSectionRow(legSupHost, row));
            if (storageMethodRow) {
                storageMethodRow.hidden = true;
                storageMethodRow.inert = true;
                scanStorage?.prepend(storageMethodRow);
            }
            storageDetailRows.forEach(row => hostSectionRow(scanStorage, row));
            if (recognitionAccordionRow) {
                recognitionAccordionRow.hidden = true;
                recognitionAccordionRow.inert = true;
            }
            if (recognitionAccordionPanel) {
                recognitionAccordionPanel.hidden = true;
                recognitionAccordionPanel.inert = true;
            }
        }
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
        let autoStandingEnabled = false;
        let boxPlacementEnabled = false;
        let boxPlacementWarning = "";
        let activeTab = "storage";
        let issuesOpen = false;
        let overallEditorOpen = false;
        let classAdvOpen = false;
        let storageOnlyDirty = false;
        let detectedSupportIds = [];
        let fullscreen = false;
        let lastCanvasVisible = null;
        let sessionCounter = 0;
        let currentSessionId = 0;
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
        }, region, {
            get: () => ({
                enabled: boxPlacementEnabled,
                position: draft?.boxPlacementPosition ? copy(draft.boxPlacementPosition) : null,
                warning: boxPlacementWarning
            }),
            set: position => {
                if (!draft) return;
                boxPlacementEnabled = true;
                draft.boxPlacementEnabled = true;
                draft.boxPlacementPosition = {x: position.x, y: position.y, z: position.z};
                boxPlacementWarning = "";
                plane = viewPoint(position).x;
                notifyChanged();
            },
            toggle: next => setBoxPlacementEnabled(Boolean(next)),
            recommend: () => {
                if (!draft || pending) return;
                boxPlacementEnabled = true;
                draft.boxPlacementEnabled = true;
                draft.boxPlacementPosition = null;
                boxPlacementWarning = "";
                void requestScan("confirm");
            }
        });
        const syncSelect = helpers.bindMode(modeRow, () => {
            generation++;
            pending = false;
            helpers.onSupportInvalidate?.();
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
            if (mode.value === "scan" && !draft) {
                activeTab = "slice";
                overallEditorOpen = true;
            }
            update();
        });
        const refreshSegButtons = markerRefreshRow
            ? Array.from(markerRefreshRow.querySelectorAll("[data-category-value]")) : [];
        const syncMarkerRefreshMode = markerRefreshRow ? () => {
            const val = markerRefreshMode?.value === "before-task" ? "before-task" : "manual";
            refreshSegButtons.forEach(btn => {
                const activeOpt = btn.dataset.categoryValue === val;
                btn.setAttribute("aria-selected", String(activeOpt));
                btn.setAttribute("aria-checked", String(activeOpt));
            });
        } : null;
        refreshSegButtons.forEach(btn => {
            btn.addEventListener("click", () => {
                if (!draft || !markerRefreshMode) return;
                const next = btn.dataset.categoryValue === "before-task" ? "before-task" : "manual";
                if (markerRefreshMode.value === next) return;
                markerRefreshMode.value = next;
                draft.markerRefreshMode = next;
                syncMarkerRefreshMode?.();
                helpers.changed();
                helpers.onAutoSaveCandidate?.();
                update(false);
            });
        });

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

        function effectiveReach() {
            const raw = draft?.playerReach;
            return typeof raw === "number" && Number.isFinite(raw) && raw > 0 ? raw : 4.5;
        }

        function setBoxPlacementEnabled(next) {
            boxPlacementEnabled = Boolean(next);
            if (boxPlacementToggle) boxPlacementToggle.checked = boxPlacementEnabled;
            if (!draft) {
                boxPlacementWarning = "";
                update(false);
                return;
            }
            draft.boxPlacementEnabled = boxPlacementEnabled;
            if (!boxPlacementEnabled) {
                draft.boxPlacementPosition = null;
                boxPlacementWarning = "";
                notifyChanged();
                return;
            }
            if (!draft.boxPlacementPosition && fresh() && !pending) {
                void requestScan("confirm");
                return;
            }
            notifyChanged();
        }

        function halfCost(eye, p, solidOccupied) {
            const reach = effectiveReach();
            const origin = [p.x, p.y, p.z];
            const closest = eye.map((v, i) => Math.max(origin[i], Math.min(origin[i] + 1, v)));
            const distance = hit => hit.reduce((sum, v, i) => sum + (v - eye[i]) ** 2, 0);
            const nearest = distance(closest);
            if (nearest > reach ** 2) return Infinity;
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
                    if (cost <= reach ** 2 && cost < best && clearRay(eye, hit, solidOccupied)) best = cost;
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
            const reach = effectiveReach();
            const centerLimit = Math.max(2.5, reach - 0.15);
            const cornerLimit = Math.max(2.5, reach - 0.05);
            const costAt = (x, z) => reachFrom(block, x, z, targets, solidOccupied, bounds);
            const centerCost = costAt(0.5, 0.5);
            if (centerCost > centerLimit ** 2) return null;
            let worstCost = centerCost;
            for (const [dx, dz] of [[0.35, 0.35], [0.65, 0.35], [0.35, 0.65], [0.65, 0.65]]) {
                const cost = costAt(dx, dz);
                if (cost > cornerLimit ** 2) return null;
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
            if (boxPlacementEnabled && draft?.boxPlacementPosition
                    && pointKey(draft.boxPlacementPosition) === pointKey(world)) {
                const chip = document.createElement("span");
                chip.className = "inspector-chip is-box";
                chip.textContent = "放盒坐标（随单片平移）";
                inspectorGroups.append(chip);
            }
        }

        /** @param {object|null} viewed @returns {void} */
        function renderBlocksOverlay(viewed) {
            const hasBox = Boolean(viewed && boxPlacementEnabled && draft?.boxPlacementPosition);
            canvas.setOverlay((showBlocksOverlay || hasBox) && viewed ? (overlayLayer, unit) => {
                const base = {
                    x: Math.min(viewed.first.x, viewed.second.x),
                    y: Math.max(viewed.first.y, viewed.second.y),
                    z: Math.min(viewed.first.z, viewed.second.z)
                };
                if (showBlocksOverlay) {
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
                }
                if (hasBox) {
                    const vp = viewPoint(draft.boxPlacementPosition);
                    if (vp.x === base.x) {
                        const gx = (vp.z - base.z) * unit;
                        const gy = (base.y - vp.y) * unit;
                        const g = document.createElementNS("http://www.w3.org/2000/svg", "g");
                        g.setAttribute("class", "box-placement-marker" + (boxPlacementWarning ? " is-warning" : ""));
                        g.setAttribute("transform", `translate(${gx} ${gy})`);
                        const rect = document.createElementNS("http://www.w3.org/2000/svg", "rect");
                        rect.setAttribute("x", "2");
                        rect.setAttribute("y", "2");
                        rect.setAttribute("width", String(unit - 4));
                        rect.setAttribute("height", String(unit - 4));
                        rect.setAttribute("rx", "5");
                        const text = document.createElementNS("http://www.w3.org/2000/svg", "text");
                        text.setAttribute("x", String(unit / 2));
                        text.setAttribute("y", String(unit / 2 + 4));
                        text.setAttribute("text-anchor", "middle");
                        text.textContent = "盒";
                        g.append(rect, text);
                        overlayLayer.append(g);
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
                    ? "before-task" : "manual",
                autoStandingEnabled: Boolean(autoStandingEnabled),
                playerReach: typeof draft.playerReach === "number" ? draft.playerReach : null,
                boxPlacementEnabled: Boolean(boxPlacementEnabled),
                boxPlacementPosition: boxPlacementEnabled && draft.boxPlacementPosition
                    ? copy(draft.boxPlacementPosition) : null};
            delete scanCopy.refreshMarkersWithTemplate;
            delete scanCopy.preserveStationsOnRescan;
            if (draft.attachmentSlots) scanCopy.attachmentSlots = displayMaps.attachmentSlots;
            const value = {kind: "category-zone", name: "扫描母版", setupMode: "scan",
                scan: scanCopy,
                overallRegion: currentRegion(), bindings: groups,
                categoryOptions: helpers.readOptions()};
            const payload = Model.payload(value);
            return {area: payload.overallArea, scan: payload.scan,
                categoryOptions: payload.categoryOptions,
                autoStandingEnabled: Boolean(autoStandingEnabled),
                boxPlacementEnabled: Boolean(boxPlacementEnabled)};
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
            mountGlobalSections();
            const manualCard = root.querySelector("#classification-manual-mode-card");
            if (manualCard) {
                manualCard.hidden = false;
                manualCard.inert = false;
            }
            if (scanStorage) {
                scanStorage.hidden = false;
                scanStorage.inert = false;
            }
            if (placedForScan !== scanning) {
                placedForScan = scanning;
                helpers.syncOptionState?.();
            }
        }

        /** @returns {string} */
        function storageMethodLabel(method) {
            return {
                bulk: "散货储存",
                mixed: "散货盒子混合",
                "per-item": "自动打包",
                box: "纯盒储存"
            }[method] || "散货储存";
        }

        /** @param {object} options @returns {string} */
        function storageMethodMeta(options) {
            if (!options) return "直接以散货存入";
            if (options.storageMethod === "mixed") {
                const bulkSlots = options.bulkPercent != null
                    ? Math.floor(options.bulkPercent * 54 / 100)
                    : (options.bulkStacks ?? 27);
                return `双箱散货 ${bulkSlots} 格 / 盒子 ${Math.max(0, 54 - bulkSlots)} 格`;
            }
            if (options.storageMethod === "per-item") {
                return `每种保留 ${options.perItemLooseStacks ?? 3} 组，超出装盒`;
            }
            if (options.storageMethod === "box") {
                return options.noCacheLocation === "specified" ? "不满盒存入指定缓存" : "不满盒留当前箱内";
            }
            return "直接以散货存入";
        }

        /** @returns {void} */
        function renderOverview(scanning, valid) {
            const Adapter = window.StowlingSupportBlockAdapter;
            const options = helpers.readOptions?.() || {};
            const validLabel = root.querySelector("#overview-valid-label");
            const validValue = root.querySelector("#overview-valid-value");
            const validMeta = root.querySelector("#overview-valid-meta");
            const abnormalLabel = root.querySelector("#overview-abnormal-label");
            const abnormalValue = root.querySelector("#overview-abnormal-value");
            const abnormalMeta = root.querySelector("#overview-abnormal-meta");
            const abnormalCard = root.querySelector("#overview-card-abnormal");
            const storageValue = root.querySelector("#overview-storage-value");
            const storageMeta = root.querySelector("#overview-storage-meta");
            const skippedMeta = root.querySelector("#overview-skipped-meta");
            const liveBanner = root.querySelector("#overview-live-banner");
            const issuesList = root.querySelector("#overview-issues-list");
            const issuesCount = root.querySelector("#overview-issues-count");
            if (!validLabel) return;

            storageValue.textContent = storageMethodLabel(options.storageMethod);
            storageMeta.textContent = storageMethodMeta(options);

            const supportInfo = helpers.getSupportSummary?.() || null;
            if (rulesTabBadge) {
                if (supportInfo && (supportInfo.problemCount > 0 || supportInfo.zoneProblem)) {
                    rulesTabBadge.hidden = false;
                    rulesTabBadge.textContent = "待核对";
                    rulesTabBadge.dataset.tone = "pending";
                } else if (supportInfo && supportInfo.assignedCount > 0) {
                    rulesTabBadge.hidden = false;
                    rulesTabBadge.textContent = `${supportInfo.assignedCount} 列`;
                    rulesTabBadge.dataset.tone = "applied";
                } else {
                    rulesTabBadge.hidden = true;
                    rulesTabBadge.textContent = "";
                    delete rulesTabBadge.dataset.tone;
                }
            }

            const overviewSlices = Array.isArray(draft?.slices) && draft.slices.length
                ? draft.slices
                : (Array.isArray(baseline?.scan?.slices) ? baseline.scan.slices : []);
            const abnormalSlices = overviewSlices.filter(slice => Boolean(slice.reason));
            const supportProblems = supportInfo?.problems || [];
            const totalIssues = abnormalSlices.length + supportProblems.length
                + (supportInfo?.zoneProblem ? 1 : 0);

            if (scanning) {
                const check = Adapter
                    ? Adapter.extractLastCheck(baseline, draft)
                    : {checked: false, totalSlices: null, validSlices: null,
                        abnormalSlices: null, skippedDisplaySlots: null, groupCount: groups.length};
                validLabel.textContent = "有效切片";
                abnormalLabel.textContent = "异常状态";
                if (!check.checked) {
                    validValue.textContent = "尚未核对";
                    validMeta.textContent = draft ? `每片 ${Math.max(1, check.groupCount)} 组 · 待确认` : "请先扫描选区";
                    abnormalValue.textContent = "—";
                    abnormalMeta.textContent = "核对后显示";
                    if (skippedMeta) skippedMeta.textContent = "";
                    if (abnormalCard) delete abnormalCard.dataset.tone;
                } else {
                    validValue.textContent = `${check.validSlices} / ${check.totalSlices} 片`;
                    validMeta.textContent = `每片 ${Math.max(1, check.groupCount)} 组绑定`;
                    abnormalValue.textContent = totalIssues > 0 ? `${totalIssues} 处异常` : "全部正常";
                    abnormalMeta.textContent = totalIssues > 0 ? "异常片已跳过，可点查看明细" : "全部通过核对";
                    if (skippedMeta) {
                        skippedMeta.textContent = check.skippedDisplaySlots > 0
                            ? `跳过 ${check.skippedDisplaySlots} 个空展示位` : "";
                    }
                    if (abnormalCard) {
                        abnormalCard.dataset.tone = totalIssues > 0 ? "warning" : "good";
                    }
                }
                if (overviewRefreshBtn) {
                    const canRefresh = Boolean(applied && valid);
                    overviewRefreshBtn.hidden = false;
                    overviewRefreshBtn.disabled = pending || !canRefresh || groups.some(group =>
                        !group.markerRegion || !group.storageRegion);
                    overviewRefreshBtn.textContent = pending ? "更新中…" : "更新展示物";
                }
                if (overviewViewIssuesBtn) {
                    overviewViewIssuesBtn.hidden = totalIssues === 0;
                    overviewViewIssuesBtn.textContent = issuesOpen ? "收起明细" : "查看明细";
                }
                if (liveBanner) {
                    if (pendingRefreshSave && lastRefreshSummary) {
                        const s = lastRefreshSummary;
                        const parts = [];
                        if (s.recoveredGroups > 0) parts.push(`恢复 ${s.recoveredGroups} 组`);
                        if (s.updatedDisplayBlocks > 0) parts.push(`更新 ${s.updatedDisplayBlocks} 个展示方块`);
                        if (s.skippedGroups > 0) parts.push(`跳过 ${s.skippedGroups} 个空展示位`);
                        const suffix = parts.length ? `（${parts.join("，")}）` : "";
                        liveBanner.hidden = false;
                        liveBanner.dataset.tone = "pending";
                        liveBanner.textContent = `展示物更新完成：${s.validSlices} / ${s.totalSlices} 片有效${suffix}。`;
                    } else if (draft && !valid) {
                        liveBanner.hidden = false;
                        liveBanner.dataset.tone = "stale";
                        liveBanner.textContent = "总选区已变化，旧核对记录已过期，请在「单片与选区」重新扫描。";
                    } else if (draft && !applied) {
                        liveBanner.hidden = false;
                        liveBanner.dataset.tone = "pending";
                        liveBanner.textContent = "识别规则或单片已改动，请在「单片与选区」点击「确认单片并应用」。";
                    } else {
                        liveBanner.hidden = true;
                        liveBanner.textContent = "";
                    }
                }
            } else {
                const bindingsCount = helpers.readBindingsCount?.() || 1;
                const recLabel = {
                    auto: "自动识别",
                    marker: "展示方块",
                    "container-item": "容器内物品识别",
                    unstackable: "不可堆叠分类"
                }[options.recognitionMode] || "自动识别";
                const scopeLabel = options.scopeMode === "selection" ? "选区模式" : "单片模式";
                validLabel.textContent = "绑定组数";
                validValue.textContent = `${bindingsCount} 组`;
                validMeta.textContent = `手动配置 · ${scopeLabel}`;
                abnormalLabel.textContent = "识别模式";
                abnormalValue.textContent = recLabel;
                abnormalMeta.textContent = options.recognitionMode === "unstackable"
                    ? "按展示框大类分流" : "手动配置的绑定范围";
                if (skippedMeta) skippedMeta.textContent = "";
                if (abnormalCard) delete abnormalCard.dataset.tone;
                if (overviewRefreshBtn) overviewRefreshBtn.hidden = true;
                if (overviewViewIssuesBtn) overviewViewIssuesBtn.hidden = totalIssues === 0;
                if (liveBanner) {
                    liveBanner.hidden = true;
                    liveBanner.textContent = "";
                }
            }

            if (overviewIssuesDrawer) {
                overviewIssuesDrawer.hidden = !issuesOpen || totalIssues === 0;
            }
            if (issuesList && issuesCount) {
                issuesList.replaceChildren();
                issuesCount.textContent = totalIssues > 0 ? `异常明细（共 ${totalIssues} 项）` : "暂无异常";
                if (supportInfo?.zoneProblem) {
                    const li = document.createElement("li");
                    li.className = "overview-issue-item";
                    const text = document.createElement("span");
                    text.textContent = `支撑方块核对：${supportInfo.zoneProblem}`;
                    const btn = document.createElement("button");
                    btn.type = "button";
                    btn.textContent = "去识别规则 →";
                    btn.addEventListener("click", () => { activeTab = "rules"; update(false); });
                    li.append(text, btn);
                    issuesList.append(li);
                }
                for (const item of supportProblems) {
                    const li = document.createElement("li");
                    li.className = "overview-issue-item";
                    const posText = item.selectedPosition
                        ? ` (${item.selectedPosition.x}, ${item.selectedPosition.y}, ${item.selectedPosition.z})` : "";
                    const text = document.createElement("span");
                    text.textContent = `支撑方块「${item.name}」${posText}：${item.problem}`;
                    const btn = document.createElement("button");
                    btn.type = "button";
                    btn.textContent = "去选位 →";
                    btn.addEventListener("click", () => {
                        activeTab = "rules";
                        update(false);
                        helpers.focusSupportItem?.(item.itemId);
                    });
                    li.append(text, btn);
                    issuesList.append(li);
                }
                for (const slice of abnormalSlices) {
                    const li = document.createElement("li");
                    li.className = "overview-issue-item";
                    const p = slice.origin;
                    const text = document.createElement("span");
                    text.textContent = `第 ${slice.index + 1} 片 (${p.x}, ${p.y}, ${p.z})：${slice.reason}`;
                    const btn = document.createElement("button");
                    btn.type = "button";
                    btn.textContent = "查看单片 →";
                    btn.addEventListener("click", () => {
                        activeTab = "slice";
                        update(false);
                        results?.scrollIntoView?.({behavior: "smooth", block: "center"});
                    });
                    li.append(text, btn);
                    issuesList.append(li);
                }
            }
            if (classAdvToggle && classAdvPanel) {
                classAdvToggle.setAttribute("aria-expanded", String(classAdvOpen));
                classAdvPanel.hidden = !classAdvOpen;
            }
            renderGroupExceptionsSummary();
            // 同步顶部紧凑总选区条
            const regionNow = currentRegion();
            if (overallSummaryCoords) {
                overallSummaryCoords.textContent = regionNow
                    ? `(${regionNow.first.x}, ${regionNow.first.y}, ${regionNow.first.z}) → (${regionNow.second.x}, ${regionNow.second.y}, ${regionNow.second.z})`
                    : "尚未填写完整总选区";
            }
            if (overallSizeBadge) {
                if (regionNow) {
                    const dx = Math.abs(regionNow.second.x - regionNow.first.x) + 1;
                    const dy = Math.abs(regionNow.second.y - regionNow.first.y) + 1;
                    const dz = Math.abs(regionNow.second.z - regionNow.first.z) + 1;
                    overallSizeBadge.textContent = `${dx} × ${dy} × ${dz} 格`;
                    overallSizeBadge.hidden = false;
                } else {
                    overallSizeBadge.hidden = true;
                }
            }
            if (overallEditToggle && overallCornersEditor) {
                const open = overallEditorOpen || !regionNow || (scanning && !draft);
                overallEditToggle.setAttribute("aria-expanded", String(open));
                overallEditToggle.textContent = open ? "收起坐标" : "修改选区";
                overallCornersEditor.hidden = !open;
            }
            if (tabHintEl) {
                tabHintEl.textContent = activeTab === "slice"
                    ? "调整总选区或单片后请点击「确认单片并应用」"
                    : "修改储存与规则设置会自动保存，无需重新扫描";
            }
        }

        /** @returns {void} */
        function renderGroupExceptionsSummary() {
            const box = root.querySelector("#classification-group-exceptions");
            const list = root.querySelector("#classification-exceptions-list");
            if (!box || !list) return;
            const overridden = helpers.readGroupExceptions?.() || [];
            box.hidden = !overridden.length;
            list.replaceChildren();
            for (const entry of overridden) {
                const li = document.createElement("li");
                li.textContent = `${entry.name}：已启用组内独立设置（${entry.summary}）`;
                list.append(li);
            }
        }

        /** @param {object|null|undefined} options @returns {object} */
        function normalizedRecognition(options) {
            const modeValue = options?.recognitionMode || "auto";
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
            const supportQuery = helpers.getSupportQueryData?.() || {assignments: []};
            const normalizedSupportAssignments = (supportQuery.assignments || [])
                .map(entry => ({
                    itemId: entry.itemId,
                    dimension: String(entry.dimension || "").trim(),
                    position: {x: entry.position.x, y: entry.position.y, z: entry.position.z}
                }))
                .sort((left, right) => left.itemId.localeCompare(right.itemId));
            return JSON.stringify({
                area: regionKey(currentRegion()),
                blocks: normalizedBlocks,
                groups: normalizedGroups,
                markerAnchors: displayMaps.markerAnchors,
                attachmentSlots: draft.attachmentSlots ? displayMaps.attachmentSlots : null,
                facilities: draft.facilities || [],
                autoStandingEnabled: Boolean(autoStandingEnabled),
                boxPlacementEnabled: Boolean(boxPlacementEnabled),
                boxPlacementPosition: boxPlacementEnabled && draft.boxPlacementPosition
                    ? draft.boxPlacementPosition : null,
                supportBlockAssignments: normalizedSupportAssignments
            });
        }

        /** @returns {void} */
        function syncFullscreenUi() {
            if (canvasStage) canvasStage.dataset.fullscreen = String(fullscreen);
            document.body.dataset.canvasFullscreen = String(fullscreen);
            if (fullscreenBtn) {
                fullscreenBtn.setAttribute("aria-pressed", String(fullscreen));
                const label = fullscreenBtn.querySelector("span");
                if (label) label.textContent = fullscreen ? "退出全屏" : "全屏编辑";
                else fullscreenBtn.textContent = fullscreen ? "退出全屏" : "全屏编辑";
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
            const allowed = active && mode.value === "scan" && Boolean(draft) && activeTab === "slice";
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
            const canvasVisible = scanning && Boolean(draft) && activeTab === "slice";
            if (!canvasVisible && fullscreen) setFullscreen(false);
            if (lastCanvasVisible !== canvasVisible) {
                lastCanvasVisible = canvasVisible;
                helpers.onCanvasVisibilityChange?.(canvasVisible);
            }
            const valid = fresh();
            if (tabsBar) {
                tabsBar.hidden = !active;
                for (const tabBtn of tabButtons) {
                    const key = tabBtn.dataset.zoneTab;
                    tabBtn.setAttribute("aria-selected", String(key === activeTab));
                }
            }
            for (const [key, panelEl] of Object.entries(tabPanels)) {
                if (!panelEl) continue;
                panelEl.hidden = !active || key !== activeTab;
            }
            if (sliceTabBadge) {
                if (!scanning) {
                    sliceTabBadge.hidden = true;
                    sliceTabBadge.textContent = "";
                    delete sliceTabBadge.dataset.tone;
                } else if (!draft) {
                    sliceTabBadge.hidden = false;
                    sliceTabBadge.textContent = "待扫描";
                    sliceTabBadge.dataset.tone = "idle";
                } else if (!valid) {
                    sliceTabBadge.hidden = false;
                    sliceTabBadge.textContent = "已过期";
                    sliceTabBadge.dataset.tone = "stale";
                } else if (applied) {
                    sliceTabBadge.hidden = true;
                    sliceTabBadge.textContent = "";
                    delete sliceTabBadge.dataset.tone;
                } else {
                    sliceTabBadge.hidden = false;
                    sliceTabBadge.textContent = "待确认";
                    sliceTabBadge.dataset.tone = "pending";
                }
            }
            if (overallCard) overallCard.hidden = false;
            if (scanOptionsBar) scanOptionsBar.hidden = !scanning;
            if (autoStandingToggle) {
                autoStandingToggle.checked = autoStandingEnabled;
                autoStandingToggle.disabled = pending;
            }
            if (boxPlacementToggle) {
                boxPlacementToggle.checked = boxPlacementEnabled;
                boxPlacementToggle.disabled = pending;
            }
            if (reachPill) {
                const reachVal = draft?.playerReach;
                if (typeof reachVal === "number" && Number.isFinite(reachVal) && reachVal > 0) {
                    reachPill.hidden = false;
                    reachPill.textContent = `手长 ${Number(reachVal.toFixed(2))} 格`;
                } else {
                    reachPill.hidden = true;
                    reachPill.textContent = "";
                }
            }
            if (boxPill) {
                const bp = boxPlacementEnabled ? draft?.boxPlacementPosition : null;
                if (bp) {
                    boxPill.hidden = false;
                    boxPill.textContent = `${bp.x}, ${bp.y}, ${bp.z}`;
                } else {
                    boxPill.hidden = true;
                    boxPill.textContent = "";
                }
            }
            if (boxWarningEl) {
                const showWarn = scanning && boxPlacementEnabled && Boolean(boxPlacementWarning);
                boxWarningEl.hidden = !showWarn;
                boxWarningEl.textContent = showWarn ? boxPlacementWarning : "";
            }
            if (recognitionResolvedPill) {
                const currentOptions = helpers.readOptions?.() || {};
                const isAuto = !currentOptions.recognitionMode || currentOptions.recognitionMode === "auto";
                if (scanning && draft && isAuto && Array.isArray(draft.templates) && draft.templates.length) {
                    const isContainer = draft.templates.every(t => t.ruleId === "MARKER_CONTAINER_CONTENTS");
                    recognitionResolvedPill.hidden = false;
                    recognitionResolvedPill.textContent = isContainer
                        ? "当前自动识别：容器内物品" : "当前自动识别：展示方块";
                } else {
                    recognitionResolvedPill.hidden = true;
                    recognitionResolvedPill.textContent = "";
                }
            }
            if (recognitionRescanBtn) {
                recognitionRescanBtn.hidden = !scanning || !draft;
                recognitionRescanBtn.disabled = pending || !currentRegion();
                recognitionRescanBtn.textContent = pending ? "扫描中…" : "按此方式重新扫描";
            }
            if (canvasStage) canvasStage.hidden = !scanning || !draft;
            if (rulesPanel) rulesPanel.hidden = false;
            syncStoragePlacement(scanning);
            const showDetails = active && (!scanning || Boolean(draft && expanded));
            helpers.reveal(panel, scanning, false);
            helpers.reveal(details, showDetails, animate);
            configuration.disabled = !showDetails;
            toggle.hidden = !scanning || !draft;
            toggle.setAttribute("aria-expanded", String(showDetails));
            start.hidden = !scanning;
            start.disabled = pending || !currentRegion();
            start.textContent = pending ? "扫描中…" : draft ? "重新扫描" : "开始扫描";
            if (rescanBtn) {
                rescanBtn.disabled = pending || !currentRegion();
                rescanBtn.textContent = pending ? "扫描中…" : "重新扫描";
            }
            apply.disabled = pending || !valid || groups.some(group =>
                !group.markerRegion || !group.storageRegion);
            apply.textContent = applied ? "已应用当前单片" : "确认单片并应用";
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
                const minLayer = viewed.first.x;
                const maxLayer = viewed.second.x;
                layer.min = String(minLayer);
                layer.max = String(maxLayer);
                plane = Math.max(minLayer, Math.min(maxLayer, plane));
                layer.value = String(plane);
                if (layerPrev) layerPrev.disabled = pending || !valid || plane <= minLayer;
                if (layerNext) layerNext.disabled = pending || !valid || plane >= maxLayer;
                if (layerMeta) {
                    const totalLayers = maxLayer - minLayer + 1;
                    layerMeta.textContent = totalLayers > 1
                        ? `第 ${plane - minLayer + 1} / ${totalLayers} 层` : "";
                }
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
                delete status.dataset.tone;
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
            const skippedSlots = (draft?.slices || []).reduce(
                (sum, slice) => sum + (slice.skippedTemplateIds?.length || 0), 0
            );
            const allFailed = Boolean(draft?.slices?.length)
                && draft.slices.every(slice => Boolean(slice.reason));
            let nextStep = null;
            if (active) {
                if (!scanning) {
                    nextStep = null;
                } else if (pending) {
                    nextStep = {tone: "idle", text: "正在读取并核对游戏选区，请稍候…",
                        actionLabel: "", actionType: ""};
                } else if (!currentRegion()) {
                    nextStep = {tone: "idle",
                        text: "请先在「单片与选区」填写总选区的 6 个整数坐标。",
                        actionLabel: activeTab !== "slice" ? "去填写总选区 →" : "",
                        actionType: "layout-setup"};
                } else if (!draft) {
                    nextStep = {tone: "idle",
                        text: "请先在「单片与选区」点击「开始扫描」，确认单片并应用。",
                        actionLabel: activeTab !== "slice" ? "去扫描 →" : "",
                        actionType: "layout-setup"};
                } else if (!valid) {
                    nextStep = {tone: "stale",
                        text: "总选区已变化，旧扫描已过期，请重新扫描并确认单片。",
                        actionLabel: activeTab !== "slice" ? "去重新扫描 →" : "",
                        actionType: "layout-setup"};
                } else if (lastConfirmEmpty || allFailed) {
                    nextStep = {tone: "error",
                        text: `当前 0 / ${draft.sliceCount} 片有效，无法保存；请查看异常原因并校正单片。`,
                        actionLabel: activeTab !== "slice" ? "去单片与选区 →" : "",
                        actionType: "layout-canvas"};
                } else if (!applied) {
                    nextStep = {tone: "pending",
                        text: "识别规则或单片已变化，请前往「单片与选区」点击「确认单片并应用」。",
                        actionLabel: activeTab !== "slice" ? "去核对并应用 →" : "",
                        actionType: "layout-apply"};
                } else if (pendingRefreshSave) {
                    nextStep = {tone: "pending",
                        text: "展示物已更新，正在写入配置或可点击「保存」。",
                        actionLabel: "", actionType: ""};
                }
            }
            const stageMeta = !scanning ? {stageText: "", stageTone: "", jumpToCanvas: false, nextStep}
                : !draft ? {stageText: "待扫描", stageTone: "idle", jumpToCanvas: false, nextStep}
                : !valid ? {stageText: "选区已变更", stageTone: "stale", jumpToCanvas: false, nextStep}
                : applied ? {stageText: `已应用 · ${goodCount}/${draft.sliceCount} 片`,
                    stageTone: "applied", jumpToCanvas: false, nextStep}
                : {stageText: "母版待确认", stageTone: "pending", jumpToCanvas: !pending, nextStep};
            helpers.setSaveEnabled(canSave(), blocked.reason, blocked.tone, stageMeta);
            if (fullscreenSaveBtn) {
                fullscreenSaveBtn.disabled = !canSave();
                if (!canSave() && blocked.reason) fullscreenSaveBtn.title = blocked.reason;
                else fullscreenSaveBtn.removeAttribute("title");
            }
            if (fullscreenTitle) {
                fullscreenTitle.textContent = helpers.getTitle?.() || "母版画布";
            }
            helpers.onStateUpdated?.({sessionId: currentSessionId, zone: baseline,
                scanDraft: draft, detectedSupportIds, scanning, applied, valid});
            renderOverview(scanning, valid);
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
                        status.dataset.tone = "error";
                        status.textContent = "方块越出母版范围或与其他方块重叠，已恢复原位置。";
                        helpers.onError?.(status.textContent, {element: status, tab: "slice"});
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
            autoStandingEnabled = Boolean(scan.autoStandingEnabled);
            boxPlacementEnabled = Boolean(scan.boxPlacementEnabled);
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

        /** @returns {object|null} */
        function buildSupportQueryRequest() {
            if (!active || mode.value !== "scan" || !draft || !fresh()) return null;
            let base;
            try {
                base = scanPayload();
            } catch (_) {
                return null;
            }
            const queryData = helpers.getSupportQueryData?.() || {assignments: [], supportBlockIds: []};
            const request = {
                area: base.area,
                scan: base.scan,
                categoryOptions: base.categoryOptions,
                supportSelectionOnly: true,
                supportBlockAssignments: copy(queryData.assignments || [])
            };
            if (Array.isArray(queryData.supportBlockIds) && queryData.supportBlockIds.length) {
                request.supportBlockIds = [...queryData.supportBlockIds];
            }
            return request;
        }

        /** @param {"preview"|"confirm"|"refresh"} action @returns {Promise<void>} */
        async function requestScan(action) {
            if (pending || !currentRegion()) return;
            const confirming = action === "confirm" || action === "refresh";
            const refreshing = action === "refresh";
            if (refreshing && !draft) return;
            const isInitialNewZoneScan = !confirming && !draft && !baseline?.scan && !baseline?.saved;
            const queryData = helpers.getSupportQueryData?.() || {assignments: [], supportBlockIds: []};
            const draftAssignments = copy(queryData.assignments || []);
            const extraSupportBlockIds = Array.isArray(queryData.supportBlockIds)
                ? [...queryData.supportBlockIds] : [];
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
                    categoryOptions: {...helpers.readOptions()},
                    autoStandingEnabled: Boolean(autoStandingEnabled),
                    boxPlacementEnabled: Boolean(boxPlacementEnabled)};
                    delete request.categoryOptions.expansionDirection;
                    delete request.categoryOptions.expansionStep;
                    if (draft) {
                        request.previousScan = previousScanPayload();
                    }
                }
                request.autoStandingEnabled = Boolean(autoStandingEnabled);
                request.boxPlacementEnabled = Boolean(boxPlacementEnabled);
                request.supportBlockAssignments = draftAssignments;
                if (extraSupportBlockIds.length) {
                    request.supportBlockIds = extraSupportBlockIds;
                }
            } catch (error) {
                const msg = error.message || "扫描参数校验失败，请检查配置。";
                status.dataset.tone = "error";
                status.textContent = msg;
                helpers.onError?.(msg);
                return;
            }
            const key = regionKey(currentRegion());
            const requestId = ++generation;
            helpers.onSupportInvalidate?.();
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
                boxPlacementWarning = String(result.boxPlacementWarning || "");
                if (!confirming) {
                    activeTab = "slice";
                    overallEditorOpen = false;
                }
                let nextOptions = copy(request.categoryOptions);
                const detectedSupports = !confirming && Array.isArray(result.detectedSupportBlockIds)
                    ? result.detectedSupportBlockIds.map(id => String(id).trim()).filter(Boolean)
                    : [];
                if (detectedSupports.length) {
                    detectedSupportIds = [...new Set([...detectedSupportIds, ...detectedSupports])];
                    // Only auto-recommend detected supports into the ignore list on a brand-new zone's first scan.
                    // Rescanning an existing or already-scanned zone must preserve the player's ignore choices.
                    if (isInitialNewZoneScan) {
                        const existing = nextOptions.ignoreSupportBlock
                            ? String(nextOptions.supportBlock || "").split(/[\s,，;；]+/).filter(Boolean)
                            : [];
                        const merged = [...new Set([...existing, ...detectedSupports])];
                        nextOptions = {...nextOptions, ignoreSupportBlock: true,
                            supportBlock: merged.join("\n")};
                    }
                }
                scanOptions = copy(nextOptions);
                helpers.writeOptions(nextOptions);
                helpers.onSupportSelectionReceived?.(
                    result.supportBlockSelection ?? null,
                    {
                        detectedSupportIds,
                        action,
                        scanDraft: draft,
                        scanning: active && mode.value === "scan",
                        valid: fresh(),
                        hasField: Object.prototype.hasOwnProperty.call(
                            result, "supportBlockSelection"
                        )
                    }
                );
                applied = confirming && result.bindings.length > 0;
                lastConfirmEmpty = confirming && result.bindings.length === 0;
                appliedFingerprint = applied ? verificationFingerprint() : "";
                pendingRefreshSave = refreshing && applied;
                storageOnlyDirty = false;
                lastRefreshSummary = refreshing ? (result.refreshSummary || null) : null;
                lastStationPreservation = !confirming ? (result.stationPreservation || null) : null;
                if (applied) {
                    const currentAssignments = helpers.getSupportQueryData?.()?.assignments
                        || draftAssignments;
                    appliedSnapshot = {scan: copy(draft), bindings: copy(groups),
                        options: copy(nextOptions),
                        supportBlockAssignments: copy(currentAssignments)};
                }
                helpers.changed();
                if (applied && baseline?.saved && (confirming || refreshing)) {
                    helpers.onAutoSaveCandidate?.({immediate: true});
                }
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
                    if (failure) {
                        const targetEl = results && results.children.length ? results : status;
                        helpers.onError?.(failure, {element: targetEl, tab: "slice"});
                        status.dataset.tone = "error";
                        status.textContent = failure;
                    } else {
                        delete status.dataset.tone;
                    }
                }
            }
        }

        /** @param {object} value @param {string} kind @returns {void} */
        function load(value, kind) {
            if (kind === "category-zone") void diagnostics.refresh();
            generation++;
            currentSessionId = ++sessionCounter;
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
            storageOnlyDirty = false;
            detectedSupportIds = [];
            issuesOpen = false;
            overallEditorOpen = false;
            classAdvOpen = false;
            lastRefreshSummary = null;
            lastStationPreservation = null;
            autoStandingEnabled = false;
            boxPlacementEnabled = false;
            boxPlacementWarning = "";
            inspectCell(null);
            if (active && value.scan) {
                acceptScan(value.scan);
                applied = value.scanApplied ?? Boolean(value.scan.slices?.length);
                if (applied) {
                    appliedSnapshot = {scan: copy(draft), bindings: copy(groups),
                        options: copy(scanOptions),
                        ...(Array.isArray(value.supportBlockAssignments)
                            ? {supportBlockAssignments: copy(value.supportBlockAssignments)} : {})};
                }
            }
            mode.value = value.setupMode || (value.scan ? "scan" : "manual");
            previousMode = mode.value;
            activeTab = active && (value.saved || Boolean(draft)) ? "storage" : "slice";
            overallEditorOpen = active && !value.saved && !draft;
            if (fullscreen) setFullscreen(false);
            syncSelect();
            helpers.onSessionStart?.({
                sessionId: currentSessionId,
                zone: baseline,
                scanDraft: draft,
                detectedSupportIds,
                scanning: active && mode.value === "scan",
                applied,
                valid: fresh()
            });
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
        recognitionRescanBtn?.addEventListener("click", () => requestScan("preview"));
        overallEditToggle?.addEventListener("click", () => {
            overallEditorOpen = !overallEditorOpen;
            renderOverview(active && mode.value === "scan", fresh());
        });
        overviewRefreshBtn?.addEventListener("click", () => requestScan("refresh"));
        overviewViewIssuesBtn?.addEventListener("click", () => {
            issuesOpen = !issuesOpen;
            update(false);
        });
        overviewIssuesClose?.addEventListener("click", () => {
            issuesOpen = false;
            update(false);
        });
        classAdvToggle?.addEventListener("click", () => {
            classAdvOpen = !classAdvOpen;
            update(false);
        });
        classOpenGroupsBtn?.addEventListener("click", () => {
            activeTab = "slice";
            if (mode.value === "scan" && draft) expanded = true;
            update(false);
            root.querySelector("#category-bindings")?.scrollIntoView?.({
                behavior: "smooth", block: "center"
            });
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
                const nextTab = tabBtn.dataset.zoneTab;
                if (!nextTab) return;
                activeTab = nextTab;
                update(false);
            });
        }
        apply.addEventListener("click", () => requestScan("confirm"));
        refreshBtn?.addEventListener("click", () => requestScan("refresh"));
        discard.addEventListener("click", () => {
            pendingRefreshSave = false;
            storageOnlyDirty = false;
            lastRefreshSummary = null;
            lastStationPreservation = null;
            const restore = {...copy(baseline), ...(appliedSnapshot ? {
                scan: copy(appliedSnapshot.scan), bindings: copy(appliedSnapshot.bindings),
                categoryOptions: copy(appliedSnapshot.options), setupMode: "scan", scanApplied: true,
                ...(Array.isArray(appliedSnapshot.supportBlockAssignments)
                    ? {supportBlockAssignments: copy(appliedSnapshot.supportBlockAssignments)} : {})
            } : {scan: null, bindings: copy(manual.bindings),
                categoryOptions: copy(manual.options)})};
            helpers.writeBindings(restore.bindings || []);
            helpers.writeOptions(restore.categoryOptions || manual.options);
            load(restore, "category-zone");
            mode.value = "scan";
            activeTab = "slice";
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
        layerPrev?.addEventListener("click", () => {
            if (!draft) return;
            plane = Math.max(Number(layer.min), plane - 1);
            canvas.reset();
            update(false);
        });
        layerNext?.addEventListener("click", () => {
            if (!draft) return;
            plane = Math.min(Number(layer.max), plane + 1);
            canvas.reset();
            update(false);
        });
        autoStandingToggle?.addEventListener("change", () => {
            autoStandingEnabled = autoStandingToggle.checked;
            if (draft) {
                draft.autoStandingEnabled = autoStandingEnabled;
                if (autoStandingEnabled && groups.every(g => !(g.standingPlan?.points?.length))) {
                    stationRecommendations(false);
                } else {
                    notifyChanged();
                }
            } else {
                update(false);
            }
        });
        boxPlacementToggle?.addEventListener("change", () => {
            setBoxPlacementEnabled(boxPlacementToggle.checked);
        });
        for (const eventName of ["input", "change"]) {
            root.addEventListener(eventName, event => {
                if (synchronizing || !active || event.target === layer) return;
                if (event.target.closest("[data-preview-isolated='true'], [data-support-ui-only='true']")) return;
                const inStorage = Boolean(event.target.closest("#zone-panel-storage"));
                const inRules = Boolean(event.target.closest("#zone-panel-rules"));
                const inDetails = Boolean(event.target.closest("#category-details"));
                if (!inStorage && !inRules && !inDetails) return;
                if (mode.value !== "scan") {
                    renderOverview(false, false);
                    helpers.onAutoSaveCandidate?.();
                    return;
                }
                if (inDetails) syncGroups();
                if (draft) scanOptions = helpers.readOptions();
                if (inStorage) {
                    storageOnlyDirty = true;
                    helpers.changed();
                    helpers.onAutoSaveCandidate?.({immediate: eventName === "change" && event.target.type !== "number"});
                    update(false);
                    return;
                }
                storageOnlyDirty = false;
                notifyChanged();
            });
        }
        root.querySelectorAll('input[id^="category-overall-"]').forEach(input => {
            input.addEventListener("input", () => {
                generation++;
                pending = false;
                helpers.onSupportInvalidate?.({areaChanged: true});
                update(false);
            });
        });
        // Library selection and new-resource creation invalidate outstanding reads before load().
        document.addEventListener("stowling:scan-invalidate", () => {
            generation++;
            pending = false;
            helpers.onSupportInvalidate?.();
        }, window.Stowling?.pageEvents);
        root.addEventListener("click", event => {
            if (!active || !draft || mode.value !== "scan") return;
            if (event.target.closest("#add-category-binding, .category-binding-remove, "
                    + "[id$='add-rule'], [id$='add-position'], .category-rule-remove")) {
                syncGroups();
                storageOnlyDirty = false;
                notifyChanged();
            }
        });
        return {load, snapshot, canSave, refresh: () => update(false),
            refreshOverviewOnly: () => renderOverview(active && mode.value === "scan", fresh()),
            buildSupportQueryRequest,
            isScanningActive: () => active && mode.value === "scan" && Boolean(draft) && fresh(),
            getSetupMode: () => mode.value,
            toggleSetupMode: () => {
                mode.value = mode.value === "scan" ? "manual" : "scan";
                mode.dispatchEvent(new Event("change", {bubbles: true}));
            },
            refreshDiagnostics: () => diagnostics.refresh(),
            setTab: tab => {
                const alias = {overview: "storage", classification: "rules", layout: "slice"}[tab] || tab;
                if (!alias || !tabPanels[alias] || activeTab === alias) return;
                activeTab = alias;
                update(false);
            },
            setOverallOpen: open => {
                overallEditorOpen = Boolean(open);
                if (overallEditorOpen) activeTab = "slice";
                update(false);
            },
            setDetailsExpanded: open => {
                expanded = Boolean(open);
                if (expanded) activeTab = "slice";
                update(false);
            },
            setAdvancedOpen: open => {
                classAdvOpen = Boolean(open);
                if (classAdvOpen) activeTab = "rules";
                update(false);
            },
            setCanvasMode: targetMode => {
                if (!targetMode) return;
                activeTab = "slice";
                update(false);
                root.querySelector(`[data-canvas-mode="${targetMode}"]`)?.click();
            },
            getTab: () => activeTab,
            handleNextStepAction: actionType => {
                if (!active) return;
                if (actionType === "layout-apply") {
                    activeTab = "slice";
                    update(false);
                    apply.scrollIntoView?.({behavior: "smooth", block: "center"});
                    apply.focus?.();
                } else if (actionType === "layout-setup") {
                    activeTab = "slice";
                    overallEditorOpen = true;
                    update(false);
                    start.scrollIntoView?.({behavior: "smooth", block: "center"});
                    start.focus?.();
                } else if (actionType === "layout-canvas") {
                    activeTab = "slice";
                    update(false);
                    results?.scrollIntoView?.({behavior: "smooth", block: "center"});
                }
            },
            syncTitle: () => {
                if (fullscreenTitle) {
                    fullscreenTitle.textContent = helpers.getTitle?.() || "单片母版画布";
                }
            },
            focusApply: () => {
                if (!active || mode.value !== "scan" || !draft) return;
                activeTab = "slice";
                update(false);
                apply.scrollIntoView?.({behavior: "smooth", block: "center"});
                apply.focus?.();
            },
            markChanged: () => {
                if (active && draft && mode.value === "scan" && !synchronizing) {
                    syncGroups();
                    storageOnlyDirty = false;
                    notifyChanged();
                } else if (active) {
                    renderOverview(mode.value === "scan", fresh());
                    helpers.onAutoSaveCandidate?.();
                }
            },
            markStorageChanged: (immediate = true) => {
                if (!active) return;
                if (mode.value === "scan") {
                    if (draft) scanOptions = helpers.readOptions();
                    storageOnlyDirty = true;
                }
                helpers.changed();
                helpers.onAutoSaveCandidate?.({immediate});
                update(false);
            },
            selectedId: () => selectedId};
    }

    window.StowlingCoordinateScan = {create, regionKey};
})();
