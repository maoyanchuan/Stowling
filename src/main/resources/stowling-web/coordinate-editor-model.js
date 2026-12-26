(() => {
    "use strict";

    const Zone = window.StowlingCategoryZoneModel;
    const types = {point: "coordinate", region: "region",
        "category-zone": "category-zone"};
    const routes = {point: "coordinates", region: "regions",
        "category-zone": "category-zones"};

    /** @param {object} value @returns {object} */
    function copy(value) {
        return JSON.parse(JSON.stringify(value));
    }

    /** @param {object} area @returns {object} */
    function region(area) {
        return {
            first: {x: area.firstX, y: area.firstY, z: area.firstZ},
            second: {x: area.secondX, y: area.secondY, z: area.secondZ}
        };
    }

    /** @param {object} value @returns {object} */
    function area(value) {
        return {firstX: value.first.x, firstY: value.first.y, firstZ: value.first.z,
            secondX: value.second.x, secondY: value.second.y, secondZ: value.second.z};
    }

    /** @param {object[]} bindings @returns {object} */
    function enclosingRegion(bindings) {
        const areas = bindings.flatMap(binding => [binding.markerArea, binding.storageArea]);
        if (!areas.length) return {first: {x: 0, y: 64, z: 0}, second: {x: 0, y: 64, z: 0}};
        const first = {};
        const second = {};
        for (const axis of ["X", "Y", "Z"]) {
            const values = areas.flatMap(bounds => [
                bounds[`first${axis}`], bounds[`second${axis}`]
            ]);
            first[axis.toLowerCase()] = Math.min(...values);
            second[axis.toLowerCase()] = Math.max(...values);
        }
        return {first, second};
    }

    /** @param {object} zone @returns {object} */
    function categoryOptions(zone) {
        const binding = zone.bindings[0] || {};
        const policy = binding.storagePolicy || {};
        return {
            scopeMode: zone.expansion ? "single" : "selection",
            recognitionMode: binding.ruleId === "MARKER_CONTAINER_CONTENTS"
                ? "container-item" : binding.ruleId === "UNSTACKABLE_ITEMS"
                    ? "unstackable" : "marker",
            storageMethod: {
                NORMAL: "bulk",
                MIXED: "mixed",
                PER_ITEM_MIXED: "per-item",
                BOX_ONLY: "box"
            }[policy.mode] || "bulk",
            arrangement: policy.arrangement || "none",
            bulkPercent: policy.mode === "MIXED" && policy.looseSlots == null ? policy.loosePercent ?? 50 : null,
            bulkStacks: policy.mode === "PER_ITEM_MIXED"
                ? Math.floor(54 * (policy.loosePercent ?? 50) / 100)
                : policy.looseSlots ?? Math.floor(54 * (policy.loosePercent ?? 50) / 100),
            perItemLooseStacks: policy.mode === "PER_ITEM_MIXED" ? (policy.looseSlots ?? 3) : 3,
            refillLoose: Boolean(policy.refillLoose),
            refillLooseFullBoxes: Boolean(policy.refillLooseFullBoxes),
            noCacheLocation: policy.partialBoxDestinationRef ? "specified" : "inside-box",
            cacheDestination: policy.partialBoxDestinationRef || "",
            ignoreSupportBlock: Boolean(binding.ignoredMarkerBlockIds?.length),
            supportBlock: (binding.ignoredMarkerBlockIds || []).join("\n"),
            ignoreMarkerPositions: false,
            ignoredMarkerPositions: [],
            ignoreRepeatedBlocks: false,
            multiItemBindingsEnabled: false,
            multiItemBindings: [],
            expansionDirection: zone.expansion?.direction || "AUTO",
            expansionStep: zone.expansion?.step || 1
        };
    }

    /** @param {object} value @returns {object} */
    function optionsPayload(value) {
        const bulkStacks = value.bulkPercent != null ? Math.floor(value.bulkPercent * 54 / 100)
            : value.bulkStacks === undefined ? 27 : value.bulkStacks;
        if (value.bulkPercent != null && (!Number.isInteger(value.bulkPercent)
                || value.bulkPercent < 0 || value.bulkPercent > 100)) throw new Error("散货比例应为 0 到 100 的整数。");
        if (!Number.isInteger(bulkStacks) || bulkStacks < 0 || bulkStacks > 54) {
            throw new Error("散货占比请填写 0 到 54 之间的整数组数。");
        }
        const perItemLooseStacks = value.perItemLooseStacks ?? 3;
        if (!Number.isInteger(perItemLooseStacks)
                || perItemLooseStacks < 1 || perItemLooseStacks > 54) {
            throw new Error("每种物品保留散货请填写 1 到 54 之间的整数组数。");
        }
        return {scopeMode: value.scopeMode || "single",
            recognitionMode: value.recognitionMode || "auto",
            unstackableOverflowRef: String(value.unstackableOverflowRef || ""),
            storageMethod: value.storageMethod || "bulk",
            bulkStacks,
            bulkPercent: value.bulkPercent ?? null,
            arrangement: value.arrangement || "none",
            refillLoose: Boolean(value.refillLoose),
            refillLooseFullBoxes: Boolean(value.refillLooseFullBoxes),
            perItemLooseStacks,
            noCacheLocation: value.noCacheLocation || "inside-box",
            cacheDestination: value.cacheDestination || "",
            ignoreSupportBlock: Boolean(value.ignoreSupportBlock),
            supportBlock: value.supportBlock || "",
            ignoreMarkerPositions: Boolean(value.ignoreMarkerPositions),
            ignoredMarkerPositions: copy(value.ignoredMarkerPositions || []),
            ignoreRepeatedBlocks: Boolean(value.ignoreRepeatedBlocks),
            multiItemBindingsEnabled: Boolean(value.multiItemBindingsEnabled),
            multiItemBindings: copy(value.multiItemBindings || [])};
    }

    /** @param {object} options @returns {void} */
    function validateRules(options) {
        /** @param {object} position @returns {boolean} */
        const validPosition = position => position && ["x", "y", "z"].every(axis =>
            Number.isInteger(position[axis]) && position[axis] >= -2147483648
                && position[axis] <= 2147483647);
        const positions = options.ignoredMarkerPositions || [];
        if (options.ignoreMarkerPositions
                && (!positions.length || !positions.every(validPosition))) {
            throw new Error("请添加排除位置，并填写完整的 X、Y、Z 整数坐标。");
        }
        if (!options.multiItemBindingsEnabled) return;
        const rules = options.multiItemBindings || [];
        if (!rules.length) throw new Error("请至少添加一条物品绑定规则。");
        const idPattern = /^[a-z0-9_.-]+:[a-z0-9_./-]+$/;
        for (const rule of rules) {
            const ids = String(rule.itemIds || "").trim().split(/\s+/).filter(Boolean);
            if (!ids.length || !ids.every(id => idPattern.test(id))) {
                throw new Error("物品绑定请每行填写一个完整物品 ID。");
            }
            if (!["marker-id", "marker-position", "container"].includes(rule.targetType)) {
                throw new Error("物品绑定目标类型无效。");
            }
            if (rule.targetType === "marker-id") {
                if (!idPattern.test(String(rule.markerId || "").trim())) {
                    throw new Error("请填写完整的识别物 ID。");
                }
            } else if (!validPosition(rule.position)) {
                throw new Error("请填写绑定目标的 X、Y、Z 整数坐标。");
            }
            if (rule.targetType === "marker-position" && options.ignoreMarkerPositions
                    && positions.some(point => ["x", "y", "z"].every(axis =>
                        point[axis] === rule.position[axis]))) {
                throw new Error("物品绑定的目标标记已被坐标排除。");
            }
        }
    }

    /** @param {object} binding @param {object} globalOptions @param {object} zone
     * @returns {object} */
    function bindingSettings(binding, globalOptions, zone) {
        if (binding.categoryOptions) {
            const fallback = categoryOptions({bindings: [binding]});
            return {optionsEnabled: Boolean(binding.optionsEnabled),
                categoryOptions: {...optionsPayload(binding.categoryOptions),
                    bulkStacks: binding.categoryOptions.bulkStacks ?? fallback.bulkStacks,
                    refillLoose: binding.categoryOptions.refillLoose ?? fallback.refillLoose,
                    refillLooseFullBoxes: binding.categoryOptions.refillLooseFullBoxes
                        ?? fallback.refillLooseFullBoxes}};
        }
        if (zone.categoryOptions) return {optionsEnabled: Boolean(binding.optionsEnabled)};
        const local = categoryOptions({bindings: [binding], expansion: zone.expansion});
        const different = JSON.stringify(optionsPayload(local))
            !== JSON.stringify(optionsPayload(globalOptions));
        return {optionsEnabled: different, categoryOptions: different ? optionsPayload(local) : null};
    }

    /** @param {object} binding @returns {object} */
    function standingDraft(binding) {
        if (binding.standingPlan) return copy(binding.standingPlan);
        return {enabled: false, points: []};
    }

    /** @param {object} bounds @param {object} child @returns {boolean} */
    function contains(bounds, child) {
        return ["X", "Y", "Z"].every(axis => {
            const values = [child[`first${axis}`], child[`second${axis}`]];
            const parent = [bounds.first[axis.toLowerCase()], bounds.second[axis.toLowerCase()]];
            return values.every(Number.isInteger) && Math.min(...values) >= Math.min(...parent)
                && Math.max(...values) <= Math.max(...parent);
        });
    }

    /** @param {object} plan @param {object} markers @param {object} storage @returns {void} */
    function validateStanding(plan, markers, storage) {
        if (!plan.enabled) return;
        if (!plan.points.length) throw new Error("请至少添加一个站立位置。");
        const used = [];
        for (const point of plan.points) {
            if (!point.position || ["x", "y", "z"].some(axis =>
                !Number.isInteger(point.position[axis]) || point.position[axis] < -2147483648
                    || point.position[axis] > (axis === "y" ? 2147483646 : 2147483647))) {
                throw new Error("请填写站立脚下方块的 X、Y、Z 整数坐标。");
            }
            const mapped = point.subregionsEnabled ?? Boolean(point.markerArea || point.storageArea);
            if (mapped && (!point.markerArea || !point.storageArea
                    || !contains(markers, point.markerArea) || !contains(storage, point.storageArea))) {
                throw new Error("子识别区与子储存区必须填写完整，并位于本绑定组的对应范围内。");
            }
            const target = mapped ? point.storageArea : area(storage);
            if (used.some(previous => ["X", "Y", "Z"].every(axis =>
                Math.min(previous[`first${axis}`], previous[`second${axis}`])
                    <= Math.max(target[`first${axis}`], target[`second${axis}`])
                && Math.max(previous[`first${axis}`], previous[`second${axis}`])
                    >= Math.min(target[`first${axis}`], target[`second${axis}`])))) {
                throw new Error("多个站位的子储存区不能重叠，请划分各自负责范围。");
            }
            used.push(target);
        }
    }

    /** @param {object} directory @returns {object[]} */
    function resources(directory) {
        const values = [];
        for (const point of directory.coordinates || []) {
            values.push({...copy(point), kind: "point"});
        }
        for (const bounds of directory.regions || []) {
            const storageMode = bounds.storageMode || "NORMAL";
            const storageEnabled = typeof bounds.storageEnabled === "boolean"
                ? bounds.storageEnabled
                : (storageMode === "BOX_MIXED" || storageMode === "BOX_PURE");
            values.push({
                ...copy(bounds),
                kind: "region",
                region: region(bounds),
                storageEnabled,
                storageMode
            });
        }
        for (const raw of directory.categoryZones || []) {
            if (raw.summary) {
                values.push({id: raw.id, name: raw.name, kind: "category-zone", summary: true});
                continue;
            }
            const normalized = Zone.normalizeCategoryZones({categoryZones: [raw]})
                .categoryZones[0];
            const source = raw.scan?.templates || raw.bindings;
            const count = raw.scan ? source.length : raw.expansion?.templateCount || source.length;
            const baseOptions = categoryOptions(raw);
            const options = {...baseOptions, ...raw.categoryOptions};
            if (raw.categoryOptions?.bulkStacks != null && raw.categoryOptions.bulkPercent == null) {
                options.bulkPercent = null;
            }
            options.bulkStacks ??= baseOptions.bulkStacks;
            options.refillLoose ??= baseOptions.refillLoose;
            options.refillLooseFullBoxes ??= baseOptions.refillLooseFullBoxes;
            values.push({id: raw.id, name: raw.name, kind: "category-zone",
                overallRegion: raw.overallArea ? region(raw.overallArea)
                    : raw.expansion ? region(raw.expansion.area)
                    : enclosingRegion(raw.bindings),
                setupMode: raw.scan ? "scan" : "manual",
                scan: raw.scan ? copy(raw.scan) : null,
                ...(raw.dimension ? {dimension: String(raw.dimension)} : {}),
                ...(raw.lastCheck !== undefined ? {lastCheck: copy(raw.lastCheck)} : {}),
                ...(raw.supportBlockSelection
                    ? {supportBlockSelection: copy(raw.supportBlockSelection)} : {}),
                ...(Array.isArray(raw.supportBlockAssignments)
                    ? {supportBlockAssignments: copy(raw.supportBlockAssignments)} : {}),
                bindings: source.slice(0, count).map((binding, index) => ({
                    id: raw.scan ? binding.id : `${raw.id}-${index}`,
                    name: String(binding.name || ""),
                    markerRegion: region(binding.markerArea),
                    storageRegion: region(binding.storageArea),
                    original: raw.scan ? Zone.normalizeBinding(binding)
                        : copy(normalized.bindings[index]),
                    standingPlan: standingDraft(binding),
                    ...bindingSettings(binding, options, raw)
                })),
                categoryOptions: options, originalOptions: copy(options),
                originalExpansion: normalized.expansion});
        }
        const order = directory.catalog?.order || [];
        for (const value of values) {
            value.saved = true;
            value.folderId = directory.catalog?.placements?.[ref(value)] || "";
        }
        const rank = value => {
            const index = order.indexOf(ref(value));
            return index < 0 ? order.length : index;
        };
        return values.sort((left, right) => rank(left) - rank(right));
    }

    /** @param {object} value @returns {string} */
    function ref(value) {
        return `${types[value.kind]}:${value.id}`;
    }

    /** @param {object} value @returns {string} */
    function route(value) {
        return `/v1/${routes[value.kind]}`;
    }

    /** @param {object} value @returns {object} */
    function payload(value) {
        const name = value.name.trim();
        if (!name) throw new Error("请填写名称。");
        if (value.kind === "point") {
            return {name, x: value.x, y: value.y, z: value.z,
                dimension: value.dimension || null, radius: value.radius ?? null};
        }
        if (value.kind === "region") {
            const storageMode = value.storageMode || "NORMAL";
            const storageEnabled = typeof value.storageEnabled === "boolean"
                ? value.storageEnabled
                : (storageMode === "BOX_MIXED" || storageMode === "BOX_PURE");
            return {name, ...area(value.region), storageEnabled, storageMode};
        }
        const globalOptions = {...value.categoryOptions, ...optionsPayload(value.categoryOptions)};
        const bindings = value.bindings.map(binding => {
            const options = binding.optionsEnabled ? binding.categoryOptions || globalOptions
                : globalOptions;
            const unstackable = globalOptions.recognitionMode === "unstackable";
            if (!unstackable) validateRules(options);
            const original = binding.original || Zone.normalizeBinding({});
            const result = copy(original);
            result.name = String(binding.name ?? original.name ?? "").trim();
            result.optionsEnabled = Boolean(binding.optionsEnabled);
            result.standingPlan = copy(binding.standingPlan || standingDraft(original));
            validateStanding(result.standingPlan, binding.markerRegion, binding.storageRegion);
            result.categoryOptions = binding.categoryOptions ? optionsPayload(binding.categoryOptions)
                : null;
            for (const [kind, bounds] of [["marker", binding.markerRegion],
                ["storage", binding.storageRegion]]) {
                for (const [key, number] of Object.entries(area(bounds))) {
                    result[kind + key[0].toUpperCase() + key.slice(1)] = number;
                }
            }
            if (!unstackable && options.recognitionMode === "unstackable") {
                throw new Error("不可堆叠分类需要在整个分类区选择。");
            }
            result.ruleId = unstackable ? "UNSTACKABLE_ITEMS"
                : options.recognitionMode === "container-item"
                    ? "MARKER_CONTAINER_CONTENTS"
                    : options.recognitionMode === "marker"
                        ? "DIRECT_BLOCK_ID"
                        : (original.ruleId || "DIRECT_BLOCK_ID");
            // Rotated marker chests cannot share a column with their wider storage slice.
            const separateBounds = ["X", "Z"].every(axis => {
                const marker = [result[`markerFirst${axis}`], result[`markerSecond${axis}`]];
                const storage = [result[`storageFirst${axis}`], result[`storageSecond${axis}`]];
                return Math.min(...marker) !== Math.min(...storage)
                    || Math.max(...marker) !== Math.max(...storage);
            });
            result.wholeStorage = result.ruleId === "MARKER_CONTAINER_CONTENTS"
                && (result.wholeStorage || (options.scopeMode === "single" && separateBounds));
            result.storagePolicy.mode = {
                bulk: "NORMAL",
                mixed: "MIXED",
                "per-item": "PER_ITEM_MIXED",
                box: "BOX_ONLY"
            }[options.storageMethod];
            const parsedOptions = optionsPayload(options);
            result.storagePolicy.looseSlots = options.storageMethod === "per-item"
                ? parsedOptions.perItemLooseStacks : parsedOptions.bulkStacks;
            result.storagePolicy.arrangement = options.storageMethod === "mixed" ? parsedOptions.arrangement : "none";
            if (options.storageMethod === "mixed" && parsedOptions.bulkPercent != null) {
                result.storagePolicy.loosePercent = parsedOptions.bulkPercent;
                result.storagePolicy.looseSlots = null;
            }
            if (options.storageMethod === "per-item") {
                result.storagePolicy.allowPartialBoxes = true;
            }
            result.storagePolicy.refillLoose = options.storageMethod === "mixed"
                && parsedOptions.refillLoose;
            result.storagePolicy.refillLooseFullBoxes = result.storagePolicy.refillLoose
                && parsedOptions.refillLooseFullBoxes;
            const hasCacheDestination = ["mixed", "box"].includes(options.storageMethod);
            if (hasCacheDestination && options.noCacheLocation === "specified"
                    && !options.cacheDestination) {
                throw new Error("请选择指定缓存位置。");
            }
            result.storagePolicy.partialBoxDestinationRef =
                hasCacheDestination && options.noCacheLocation === "specified"
                    ? options.cacheDestination : null;
            result.ignoredMarkerBlockIds = !unstackable && options.ignoreSupportBlock
                ? options.supportBlock.split(/[\s,，;；]+/).filter(Boolean) : [];
            if (!unstackable && options.ignoreSupportBlock
                    && !result.ignoredMarkerBlockIds.length) {
                throw new Error("请填写要忽略的支撑方块 ID。");
            }
            return result;
        });
        const scanning = value.setupMode === "scan" || (!value.setupMode && Boolean(value.scan));
        if (scanning && !value.scan) throw new Error("请先扫描并确认母版。");
        if (scanning && !["x", "y", "z"].every(axis => {
            const suffix = axis.toUpperCase();
            const a = [value.scan.area[`first${suffix}`], value.scan.area[`second${suffix}`]];
            const b = [value.overallRegion.first[axis], value.overallRegion.second[axis]];
            return Math.min(...a) === Math.min(...b) && Math.max(...a) === Math.max(...b);
        })) throw new Error("总选区已改变，请重新扫描。");
        let expansion = null;
        const hasExpansion = value.bindings.some(binding => (binding.optionsEnabled
            ? binding.categoryOptions?.scopeMode || globalOptions.scopeMode
            : globalOptions.scopeMode) === "single");
        if (hasExpansion && !scanning) {
            const bounds = area(value.overallRegion);
            expansion = {...value.originalExpansion,
                areaFirstX: bounds.firstX, areaFirstY: bounds.firstY, areaFirstZ: bounds.firstZ,
                areaSecondX: bounds.secondX, areaSecondY: bounds.secondY,
                areaSecondZ: bounds.secondZ,
                direction: globalOptions.expansionDirection || "AUTO",
                step: Number(globalOptions.expansionStep || 1)};
        }
        const result = Zone.payload({name, bindings, expansion, overallArea: area(value.overallRegion),
            categoryOptions: optionsPayload(globalOptions)});
        if (scanning) {
            result.scan = {...copy(value.scan), templates: result.bindings.map((binding, index) => {
                const draft = value.bindings[index];
                const original = value.scan.templates.find(template => template.id === draft.id);
                const id = /^[0-9a-f-]{36}$/i.test(draft.id) ? draft.id : crypto.randomUUID();
                return {id, name: binding.name,
                    markerArea: area(draft.markerRegion), storageArea: area(draft.storageRegion),
                    ruleId: binding.ruleId, ignoredMarkerBlockIds: binding.ignoredMarkerBlockIds,
                    storagePolicy: binding.storagePolicy, standingArea: binding.standingArea,
                    standingPlan: binding.standingPlan, wholeStorage: false,
                    optionsEnabled: binding.optionsEnabled,
                    categoryOptions: binding.categoryOptions || null,
                    containerOverrides: binding.containerOverrides.map((override, i) => ({
                        id: original?.containerOverrides?.[i]?.id || crypto.randomUUID(),
                        storagePosition: {x: override.storageX, y: override.storageY,
                            z: override.storageZ}, mode: override.mode, itemIds: override.itemIds
                    }))};
            })};
            const anchors = {};
            const slots = {};
            for (let index = 0; index < value.bindings.length; index++) {
                const draft = value.bindings[index];
                const prior = value.scan.templates.find(template => template.id === draft.id);
                const anchor = value.scan.markerAnchors?.[draft.id];
                if (anchor && prior && contains(draft.markerRegion, prior.markerArea)
                        && contains(region(prior.markerArea), area(draft.markerRegion))) {
                    const id = result.scan.templates[index].id;
                    anchors[id] = copy(anchor);
                    const item = value.scan.attachmentSlots?.[draft.id];
                    if (item) slots[id] = copy(item);
                }
            }
            result.scan.markerAnchors = anchors;
            if (value.scan.attachmentSlots) result.scan.attachmentSlots = slots;
            delete result.scan.refreshMarkersWithTemplate;
            delete result.scan.preserveStationsOnRescan;
            delete result.scan.supportBlockSelection;
            delete result.scan.supportBlockAssignments;
            delete result.scan.supportBlockIds;
            delete result.scan.supportSelectionOnly;
            result.scan.markerRefreshMode = value.scan.markerRefreshMode === "before-task"
                ? "before-task" : "manual";
            result.scan.autoStandingEnabled = Boolean(value.scan.autoStandingEnabled);
            if (typeof value.scan.playerReach === "number" && Number.isFinite(value.scan.playerReach)
                    && value.scan.playerReach > 0) {
                result.scan.playerReach = value.scan.playerReach;
            } else {
                delete result.scan.playerReach;
            }
            result.scan.boxPlacementEnabled = Boolean(value.scan.boxPlacementEnabled);
            if (result.scan.boxPlacementEnabled && value.scan.boxPlacementPosition
                    && ["x", "y", "z"].every(axis => Number.isInteger(value.scan.boxPlacementPosition[axis]))) {
                result.scan.boxPlacementPosition = copy(value.scan.boxPlacementPosition);
            } else {
                result.scan.boxPlacementPosition = null;
            }
            if (value.reverifyScanOnSave) {
                result.reverifyScanOnSave = true;
            }
        }
        if (Array.isArray(value.supportBlockAssignments)) {
            result.supportBlockAssignments = normalizeSupportAssignments(
                value.supportBlockAssignments, value.dimension || value.scan?.dimension || ""
            );
        }
        return result;
    }

    /** @param {Array<object>} entries @param {string} [defaultDimension] @returns {Array<object>} */
    function normalizeSupportAssignments(entries, defaultDimension = "") {
        const deduped = new Map();
        for (const entry of entries || []) {
            const itemId = String(entry?.itemId || "").trim();
            const pos = entry?.position;
            if (!itemId || !pos || !["x", "y", "z"].every(axis => Number.isInteger(pos[axis]))) {
                continue;
            }
            const dimension = String(entry.dimension || defaultDimension || "").trim();
            deduped.set(itemId, {
                itemId,
                ...(dimension ? {dimension} : {}),
                position: {x: pos.x, y: pos.y, z: pos.z}
            });
        }
        return Array.from(deduped.values());
    }

    /** @param {object} scan @returns {object[]} */
    function scanBindings(scan) {
        return scan.templates.map(binding => ({id: binding.id, name: binding.name,
            markerRegion: region(binding.markerArea), storageRegion: region(binding.storageArea),
            original: Zone.normalizeBinding(binding), standingPlan: standingDraft(binding),
            optionsEnabled: Boolean(binding.optionsEnabled),
            categoryOptions: binding.categoryOptions ? copy(binding.categoryOptions) : null}));
    }

    const BLOCK_ZH_NAMES = Object.freeze({
        "minecraft:quartz_block": "石英块",
        "minecraft:smooth_quartz": "平滑石英块",
        "minecraft:quartz_stairs": "石英楼梯",
        "minecraft:smooth_quartz_stairs": "平滑石英楼梯",
        "minecraft:quartz_slab": "石英台阶",
        "minecraft:smooth_quartz_slab": "平滑石英台阶",
        "minecraft:chiseled_quartz_block": "雕纹石英块",
        "minecraft:quartz_pillar": "石英柱",
        "minecraft:quartz_bricks": "石英砖",
        "minecraft:stone": "石头",
        "minecraft:smooth_stone": "平滑石头",
        "minecraft:smooth_stone_slab": "平滑石台阶",
        "minecraft:cobblestone": "圆石",
        "minecraft:stone_bricks": "石砖",
        "minecraft:deepslate": "深板岩",
        "minecraft:cobbled_deepslate": "深板岩圆石",
        "minecraft:polished_deepslate": "磨制深板岩",
        "minecraft:deepslate_bricks": "深板岩砖",
        "minecraft:deepslate_tiles": "深板岩瓦",
        "minecraft:oak_planks": "橡木木板",
        "minecraft:spruce_planks": "云杉木板",
        "minecraft:birch_planks": "白桦木板",
        "minecraft:dark_oak_planks": "深色橡木木板",
        "minecraft:glass": "玻璃",
        "minecraft:tinted_glass": "遮光玻璃",
        "minecraft:white_stained_glass": "白色染色玻璃",
        "minecraft:light_gray_stained_glass": "淡灰色染色玻璃",
        "minecraft:gray_stained_glass": "灰色染色玻璃",
        "minecraft:white_concrete": "白色混凝土",
        "minecraft:light_gray_concrete": "淡灰色混凝土",
        "minecraft:gray_concrete": "灰色混凝土",
        "minecraft:black_concrete": "黑色混凝土",
        "minecraft:iron_block": "铁块",
        "minecraft:sea_lantern": "海晶灯",
        "minecraft:glowstone": "荧石",
        "minecraft:shroomlight": "菌光体",
        "minecraft:obsidian": "黑曜石",
        "minecraft:sculk": "幽匿块",
        "minecraft:sandstone": "砂岩",
        "minecraft:smooth_sandstone": "平滑砂岩",
        "minecraft:terracotta": "陶瓦",
        "minecraft:bricks": "红砖块",
        "minecraft:calcite": "方解石",
        "minecraft:tuff": "凝灰岩",
        "minecraft:andesite": "安山岩",
        "minecraft:polished_andesite": "磨制安山岩",
        "minecraft:diorite": "闪长岩",
        "minecraft:polished_diorite": "磨制闪长岩",
        "minecraft:granite": "花岗岩",
        "minecraft:polished_granite": "磨制花岗岩",
        "minecraft:blackstone": "黑石",
        "minecraft:polished_blackstone": "磨制黑石",
        "minecraft:basalt": "玄武岩",
        "minecraft:end_stone": "末地石",
        "minecraft:netherrack": "下界岩",
        "minecraft:prismarine": "海晶石",
        "minecraft:purpur_block": "紫珀块",
        "minecraft:white_wool": "白色羊毛",
        "minecraft:dirt": "泥土",
        "minecraft:grass_block": "草方块",
        "minecraft:sand": "沙子",
        "minecraft:gravel": "沙砾",
        "minecraft:ice": "冰",
        "minecraft:packed_ice": "浮冰",
        "minecraft:blue_ice": "蓝冰",
        "minecraft:chest": "箱子",
        "minecraft:trapped_chest": "陷阱箱",
        "minecraft:barrel": "木桶",
        "minecraft:hopper": "漏斗",
        "minecraft:shulker_box": "潜影盒",
        "minecraft:iron_ingot": "铁锭",
        "minecraft:gold_ingot": "金锭",
        "minecraft:copper_ingot": "铜锭",
        "minecraft:netherite_ingot": "下界合金锭",
        "minecraft:iron_nugget": "铁粒",
        "minecraft:gold_nugget": "金粒",
        "minecraft:diamond": "钻石",
        "minecraft:emerald": "绿宝石",
        "minecraft:redstone": "红石粉",
        "minecraft:lapis_lazuli": "青金石",
        "minecraft:coal": "煤炭",
        "minecraft:charcoal": "木炭",
        "minecraft:quartz": "下界石英",
        "minecraft:glowstone_dust": "荧石粉",
        "minecraft:blaze_rod": "烈焰棒",
        "minecraft:ender_pearl": "末影珍珠",
        "minecraft:bone": "骨头",
        "minecraft:gunpowder": "火药",
        "minecraft:string": "线",
        "minecraft:arrow": "箭",
        "minecraft:slime_ball": "黏液球",
        "minecraft:stick": "木棍",
        "minecraft:torch": "火把",
        "minecraft:redstone_torch": "红石火把",
        "minecraft:repeater": "红石中继器",
        "minecraft:comparator": "红石比较器",
        "minecraft:piston": "活塞",
        "minecraft:sticky_piston": "黏性活塞",
        "minecraft:observer": "侦测器",
        "minecraft:dropper": "投掷器",
        "minecraft:dispenser": "发射器",
        "minecraft:clay_ball": "黏土球",
        "minecraft:paper": "纸",
        "minecraft:book": "书",
        "minecraft:leather": "皮革",
        "minecraft:wheat": "小麦",
        "minecraft:sugar_cane": "甘蔗",
        "minecraft:bamboo": "竹子",
        "minecraft:oak_log": "橡木原木",
        "minecraft:spruce_log": "云杉原木",
        "minecraft:birch_log": "白桦原木",
        "minecraft:dark_oak_log": "深色橡木原木",
        "minecraft:iron_ore": "铁矿石",
        "minecraft:gold_ore": "金矿石",
        "minecraft:diamond_ore": "钻石矿石"
    });

    const COMMON_SUPPORT_PRESETS = Object.freeze([
        "minecraft:quartz_block",
        "minecraft:smooth_quartz",
        "minecraft:quartz_stairs",
        "minecraft:smooth_quartz_stairs",
        "minecraft:quartz_slab",
        "minecraft:smooth_quartz_slab",
        "minecraft:smooth_stone",
        "minecraft:glass",
        "minecraft:white_concrete",
        "minecraft:deepslate_bricks"
    ]);

    /** @param {string} value @returns {boolean} */
    function isResourceId(value) {
        return /^[a-z0-9_.-]+:[a-z0-9_./-]+$/i.test(String(value || "").trim());
    }

    /** @param {string} itemId @param {string} [explicitName] @returns {string} */
    function displayNameForBlock(itemId, explicitName = "") {
        const direct = String(explicitName || "").trim();
        if (direct) return direct;
        const raw = String(itemId || "").trim();
        if (!raw) return "未命名物品";
        if (!isResourceId(raw) && /[^\x00-\x7f]/.test(raw)) return raw;
        const normalized = raw.toLowerCase();
        if (BLOCK_ZH_NAMES[normalized]) return BLOCK_ZH_NAMES[normalized];
        return normalized.replace(/^minecraft:/, "").replaceAll("_", " ") || "未命名物品";
    }

    /** @param {string} itemId @returns {string} */
    function iconKindForBlock(itemId) {
        const id = String(itemId || "").toLowerCase();
        if (id.includes("stairs")) return "stairs";
        if (id.includes("slab")) return "slab";
        if (id.includes("glass")) return "glass";
        if (id.includes("quartz")) return "quartz";
        if (id.includes("planks") || id.includes("wood") || id.includes("log")) return "wood";
        if (id.includes("stone") || id.includes("deepslate") || id.includes("brick")) return "stone";
        return "block";
    }

    /** @param {string} text @returns {string[]} */
    function parseSupportBlockIds(text) {
        return [...new Set(String(text || "").split(/[\s,，;；]+/).map(s => s.trim()).filter(Boolean))];
    }

    /** @param {string|null|undefined} value @returns {string} */
    function normalizeDimension(value) {
        return String(value || "").trim().toLowerCase();
    }

    /** @param {object|null|undefined} a @param {object|null|undefined} b @returns {boolean} */
    function samePosition(a, b) {
        return Boolean(a && b && a.x === b.x && a.y === b.y && a.z === b.z);
    }

    /**
     * Compare two selections by both dimension and XYZ coordinates.
     * @param {object|null|undefined} aPos
     * @param {string|null|undefined} aDim
     * @param {object|null|undefined} bPos
     * @param {string|null|undefined} bDim
     * @returns {boolean}
     */
    function sameSelection(aPos, aDim, bPos, bDim) {
        if (!samePosition(aPos, bPos)) return false;
        const leftDim = normalizeDimension(aDim);
        const rightDim = normalizeDimension(bDim);
        if (!leftDim && !rightDim) return true;
        return leftDim === rightDim;
    }

    /** @param {object|null|undefined} point @returns {object|null} */
    function clonePosition(point) {
        if (!point || !["x", "y", "z"].every(axis => Number.isInteger(point[axis]))) return null;
        return {x: point.x, y: point.y, z: point.z};
    }

    /**
     * Normalize last-check statistics cleanly, distinguishing unknown/unchecked from explicit 0.
     * @param {object|null|undefined} zone
     * @param {object|null|undefined} scanDraft
     * @returns {{checked: boolean, totalSlices: number|null, validSlices: number|null,
     *   abnormalSlices: number|null, skippedDisplaySlots: number|null, groupCount: number}}
     */
    function extractLastCheck(zone, scanDraft) {
        const groupCount = scanDraft?.templates?.length || zone?.bindings?.length || 0;
        if (zone?.lastCheck && typeof zone.lastCheck === "object") {
            const total = Number.isInteger(zone.lastCheck.totalSlices) ? zone.lastCheck.totalSlices : null;
            const valid = Number.isInteger(zone.lastCheck.validSlices) ? zone.lastCheck.validSlices : null;
            const abnormal = Number.isInteger(zone.lastCheck.abnormalSlices)
                ? zone.lastCheck.abnormalSlices
                : (total !== null && valid !== null ? Math.max(0, total - valid) : null);
            const skipped = Number.isInteger(zone.lastCheck.skippedDisplaySlots)
                ? zone.lastCheck.skippedDisplaySlots : null;
            return {checked: total !== null || valid !== null, totalSlices: total,
                validSlices: valid, abnormalSlices: abnormal,
                skippedDisplaySlots: skipped, groupCount};
        }
        const sliceSource = Array.isArray(scanDraft?.slices) && scanDraft.slices.length
            ? scanDraft
            : (Array.isArray(zone?.scan?.slices) && zone.scan.slices.length ? zone.scan : null);
        const slices = sliceSource ? sliceSource.slices : [];
        if (!slices.length) {
            return {checked: false, totalSlices: null, validSlices: null,
                abnormalSlices: null, skippedDisplaySlots: null, groupCount};
        }
        const total = Number.isInteger(sliceSource.sliceCount) ? sliceSource.sliceCount : slices.length;
        const valid = slices.filter(slice => !slice.reason).length;
        const abnormal = slices.filter(slice => Boolean(slice.reason)).length;
        const skipped = slices.reduce(
            (sum, slice) => sum + (slice.skippedTemplateIds?.length || 0), 0
        );
        return {checked: true, totalSlices: total, validSlices: valid,
            abnormalSlices: abnormal, skippedDisplaySlots: skipped, groupCount};
    }

    /**
     * Independent preview-only scenarios mirroring examples.json.
     * Tagged previewOnly: true and strictly isolated from game save requests.
     * @returns {Array<object>}
     */
    function previewScenarios() {
        return copy([
            {
                id: "normal-warehouse",
                previewOnly: true,
                name: "正常仓库",
                dimension: "minecraft:overworld",
                supportSelectionAvailable: true,
                lastCheck: {totalSlices: 16, validSlices: 16, skippedDisplaySlots: 0},
                items: [
                    {
                        itemId: "minecraft:quartz_block",
                        name: "石英块",
                        ignoreAsSupport: true,
                        selectedPosition: {x: 108, y: 64, z: 380},
                        candidates: [
                            {columnLabel: "第 8 列", position: {x: 108, y: 64, z: 380},
                                displayItems: ["铁锭"], available: true},
                            {columnLabel: "第 12 列", position: {x: 112, y: 64, z: 380},
                                displayItems: [], available: true}
                        ]
                    },
                    {
                        itemId: "minecraft:smooth_quartz",
                        name: "平滑石英块",
                        ignoreAsSupport: true,
                        selectedPosition: {x: 109, y: 64, z: 380},
                        candidates: [
                            {columnLabel: "第 9 列", position: {x: 109, y: 64, z: 380},
                                displayItems: [], available: true},
                            {columnLabel: "第 13 列", position: {x: 113, y: 64, z: 380},
                                displayItems: [], available: true}
                        ]
                    },
                    {
                        itemId: "minecraft:quartz_stairs",
                        name: "石英楼梯",
                        ignoreAsSupport: true,
                        selectedPosition: {x: 110, y: 64, z: 380},
                        candidates: [
                            {columnLabel: "第 10 列", position: {x: 110, y: 64, z: 380},
                                displayItems: [], available: true},
                            {columnLabel: "第 14 列", position: {x: 114, y: 64, z: 380},
                                displayItems: [], available: true}
                        ]
                    },
                    {
                        itemId: "minecraft:smooth_quartz_stairs",
                        name: "平滑石英楼梯",
                        ignoreAsSupport: true,
                        selectedPosition: null,
                        candidates: [
                            {columnLabel: "第 11 列", position: {x: 111, y: 64, z: 380},
                                displayItems: [], available: true},
                            {columnLabel: "第 15 列", position: {x: 115, y: 64, z: 380},
                                displayItems: [], available: true}
                        ]
                    }
                ]
            },
            {
                id: "legacy-warehouse",
                previewOnly: true,
                name: "旧版仓库",
                dimension: "minecraft:overworld",
                supportSelectionAvailable: false,
                lastCheck: null,
                items: [
                    {
                        itemId: "minecraft:quartz_block",
                        name: "石英块",
                        ignoreAsSupport: true,
                        selectedPosition: null,
                        candidates: null
                    }
                ]
            },
            {
                id: "material-changed",
                previewOnly: true,
                name: "目标材质变化",
                dimension: "minecraft:overworld",
                supportSelectionAvailable: true,
                lastCheck: {totalSlices: 16, validSlices: 15, skippedDisplaySlots: 0},
                items: [
                    {
                        itemId: "minecraft:quartz_block",
                        name: "石英块",
                        ignoreAsSupport: true,
                        selectedPosition: {x: 108, y: 64, z: 380},
                        candidates: [
                            {columnLabel: "第 8 列", position: {x: 108, y: 64, z: 380},
                                displayItems: ["铁锭"], available: false, reason: "方块材质已变化"},
                            {columnLabel: "第 12 列", position: {x: 112, y: 64, z: 380},
                                displayItems: [], available: true}
                        ],
                        problem: "第 8 列已换成平滑石英块，请重新选择石英块的位置。"
                    }
                ]
            },
            {
                id: "selection-unloaded",
                previewOnly: true,
                name: "选区未加载",
                dimension: "minecraft:overworld",
                supportSelectionAvailable: true,
                lastCheck: null,
                problem: "请靠近仓库，等选区完整加载后再核对。",
                items: [
                    {
                        itemId: "minecraft:smooth_quartz",
                        name: "平滑石英块",
                        ignoreAsSupport: true,
                        selectedPosition: {x: 109, y: 64, z: 380},
                        candidates: null
                    }
                ]
            }
        ]);
    }

    /**
     * Adapt either real backend zone data or an explicit preview scenario into one unified UI model.
     * Draft assignments are kept strictly separate from server query results so stale responses
     * can never overwrite user edits or cleared selections.
     * @param {object} params
     * @returns {object}
     */
    function adaptSupportState({zone = null, scanDraft = null, options = null,
        detectedIds = [], previewScenario = null, liveSelection = undefined,
        draftAssignments = undefined, manualQueryIds = [], removedIds = [],
        areaStale = false} = {}) {
        if (previewScenario) {
            const dim = String(previewScenario.dimension || "minecraft:overworld");
            const items = (previewScenario.items || []).map(item => normalizeSupportItem(item, dim));
            return {
                previewOnly: true,
                scenarioId: previewScenario.id || "",
                scenarioName: previewScenario.name || "演示样例",
                available: Boolean(previewScenario.supportSelectionAvailable),
                received: true,
                areaStale: false,
                dimension: dim,
                problem: String(previewScenario.problem || ""),
                lastCheck: extractLastCheck(previewScenario, null),
                items
            };
        }
        const staleArea = Boolean(areaStale);
        const backend = staleArea
            ? null
            : (liveSelection !== undefined
                ? liveSelection
                : (zone?.supportBlockSelection || scanDraft?.supportBlockSelection || null));
        const dimension = String(backend?.dimension || zone?.dimension || scanDraft?.dimension || "").trim();
        const available = !staleArea && Boolean(backend?.supportSelectionAvailable);
        const liveById = new Map();
        for (const rawItem of backend?.items || []) {
            const normalized = normalizeSupportItem(rawItem, dimension);
            if (normalized.itemId) liveById.set(normalized.itemId, normalized);
        }
        const hasExplicitDraft = Array.isArray(draftAssignments);
        const sourceAssignments = hasExplicitDraft
            ? draftAssignments
            : (Array.isArray(zone?.supportBlockAssignments)
                ? zone.supportBlockAssignments
                : (Array.isArray(scanDraft?.supportBlockAssignments)
                    ? scanDraft.supportBlockAssignments : []));
        const draftById = new Map();
        for (const entry of normalizeSupportAssignments(sourceAssignments)) {
            draftById.set(entry.itemId, entry);
        }
        const ignoreEnabled = Boolean(options?.ignoreSupportBlock);
        const configuredIds = parseSupportBlockIds(options?.supportBlock || "");
        const ignoredSet = new Set(ignoreEnabled ? configuredIds : []);
        const removedSet = new Set(available ? [] : (removedIds || []));
        const orderedIds = [];
        const seen = new Set();
        const addId = raw => {
            const id = String(raw || "").trim();
            if (!id || seen.has(id) || removedSet.has(id)) return;
            seen.add(id);
            orderedIds.push(id);
        };
        for (const id of liveById.keys()) addId(id);
        for (const id of draftById.keys()) addId(id);
        for (const id of configuredIds) addId(id);
        for (const id of detectedIds || []) addId(id);
        for (const id of manualQueryIds || []) addId(id);

        const items = orderedIds.map(itemId => {
            const live = liveById.get(itemId) || null;
            const draft = draftById.get(itemId) || null;
            const selectedPosition = draft ? clonePosition(draft.position) : null;
            const selectedDimension = draft ? String(draft.dimension || "").trim() : "";
            const effectiveDimension = selectedDimension || live?.dimension || dimension;
            const candidates = live ? live.candidates : null;
            const matched = selectedPosition && Array.isArray(candidates)
                ? candidates.find(candidate => sameSelection(
                    candidate.position,
                    candidate.dimension || dimension,
                    selectedPosition,
                    effectiveDimension
                )) || null
                : null;
            const crossDimension = Boolean(
                selectedPosition && selectedDimension && dimension
                && normalizeDimension(selectedDimension) !== normalizeDimension(dimension)
            );
            const serverEvaluatedDraft = Boolean(live && (
                selectedPosition
                    ? (sameSelection(live.selectedPosition, live.dimension || dimension,
                        selectedPosition, effectiveDimension)
                        || (samePosition(live.selectedPosition, selectedPosition)
                            && Boolean(live.problem || live.stale)))
                    : !live.selectedPosition
            ));
            let problem = "";
            let stale = false;
            if (staleArea) {
                if (selectedPosition) {
                    problem = "总选区已变化，请重新扫描后核对当前指定位置。";
                    stale = true;
                }
            } else {
                if (serverEvaluatedDraft) {
                    problem = String(live.problem || (matched && !matched.available ? matched.reason : "") || "");
                    stale = Boolean(live.stale || problem || (matched && !matched.available));
                }
                if (crossDimension && !problem) {
                    problem = `已指定位置位于维度 ${selectedDimension}，与当前选区维度 ${dimension} 不一致，请重新选择位置。`;
                    stale = true;
                } else if (!serverEvaluatedDraft && selectedPosition && matched && !matched.available) {
                    problem = matched.reason || "当前目标位置不可选";
                    stale = true;
                }
            }
            const ignoreAsSupport = options
                ? ignoredSet.has(itemId)
                : (live ? live.ignoreAsSupport : false);
            return {
                itemId,
                name: displayNameForBlock(itemId, live?.name),
                iconKind: iconKindForBlock(itemId),
                source: live ? "live" : draft ? "saved"
                    : (manualQueryIds?.includes(itemId) ? "manual" : "detected"),
                dimension: effectiveDimension,
                zoneDimension: dimension,
                ignoreAsSupport,
                selectedPosition,
                selectedDimension,
                candidates,
                problem,
                conflictNote: live ? live.conflictNote : "",
                stale
            };
        });
        return {
            previewOnly: false,
            scenarioId: "",
            scenarioName: "",
            available,
            received: !staleArea && Boolean(backend),
            areaStale: staleArea,
            dimension,
            problem: staleArea
                ? "总选区已变化，旧候选位置已失效，请前往「布局编辑」重新扫描并核对布局。"
                : String(backend?.problem || ""),
            lastCheck: extractLastCheck(zone, scanDraft),
            items
        };
    }

    /** @param {object} raw @param {string} defaultDimension @returns {object} */
    function normalizeSupportItem(raw, defaultDimension) {
        const itemId = String(raw?.itemId || "").trim();
        const itemDimension = String(raw?.dimension || defaultDimension || "").trim();
        const selectedPosition = clonePosition(raw?.selectedPosition);
        const candidates = Array.isArray(raw?.candidates)
            ? raw.candidates.map(candidate => {
                const storagePositions = Array.isArray(candidate?.storagePositions)
                    ? candidate.storagePositions.map(clonePosition).filter(Boolean)
                    : [];
                const sliceIndex = Number.isInteger(candidate?.sliceIndex)
                    ? candidate.sliceIndex : null;
                return {
                    sliceIndex,
                    columnLabel: String(candidate?.columnLabel || ""),
                    position: clonePosition(candidate?.position),
                    dimension: String(candidate?.dimension || defaultDimension || itemDimension || "").trim(),
                    storagePositions,
                    displayItems: Array.isArray(candidate?.displayItems)
                        ? candidate.displayItems.map(entry => String(entry || "").trim()).filter(Boolean)
                        : [],
                    available: candidate?.available !== false,
                    reason: String(candidate?.reason || "")
                };
            }).filter(candidate => Boolean(candidate.position))
            : null;
        const matched = selectedPosition && candidates
            ? candidates.find(candidate => sameSelection(
                candidate.position, candidate.dimension || itemDimension,
                selectedPosition, itemDimension
            )) || null
            : null;
        const problem = String(raw?.problem || (matched && !matched.available ? matched.reason : "") || "");
        return {
            itemId,
            name: displayNameForBlock(itemId, raw?.name),
            iconKind: iconKindForBlock(itemId),
            source: String(raw?.source || "detected"),
            dimension: itemDimension,
            zoneDimension: String(defaultDimension || "").trim(),
            ignoreAsSupport: raw?.ignoreAsSupport !== false,
            selectedPosition,
            selectedDimension: selectedPosition ? itemDimension : "",
            candidates,
            problem,
            conflictNote: String(raw?.conflictNote || ""),
            stale: Boolean(raw?.stale || problem || (matched && !matched.available))
        };
    }

    /**
     * Extract saveable real-mode assignments (never returns data for previewOnly states).
     * @param {object} state
     * @returns {Array<object>|null}
     */
    function toSaveAssignments(state) {
        if (!state || state.previewOnly || !state.available) return null;
        return normalizeSupportAssignments(
            (state.items || [])
                .filter(item => item.selectedPosition)
                .map(item => ({
                    itemId: item.itemId,
                    dimension: item.selectedDimension || item.dimension || state.dimension || "",
                    position: item.selectedPosition
                })),
            state.dimension || ""
        );
    }

    window.StowlingSupportBlockAdapter = Object.freeze({
        BLOCK_ZH_NAMES,
        COMMON_SUPPORT_PRESETS,
        isResourceId,
        displayNameForBlock,
        iconKindForBlock,
        parseSupportBlockIds,
        normalizeDimension,
        samePosition,
        sameSelection,
        extractLastCheck,
        previewScenarios,
        adaptSupportState,
        normalizeSupportItem,
        normalizeSupportAssignments,
        toSaveAssignments
    });

    window.StowlingCoordinateEditorModel = Object.freeze({resources, payload, ref, route, copy,
        scanBindings});
})();
