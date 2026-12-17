(() => {
    "use strict";

    const moduleId = "AUTO_CRAFT_RESTOCK";
    const SOURCE_KINDS = Object.freeze([
        {kind: "FOLDER", label: "文件夹"},
        {kind: "CHEST", label: "指定箱子"},
        {kind: "WAREHOUSE", label: "已保存仓库"},
        {kind: "REGION", label: "普通区域"},
        {kind: "CATEGORY_ZONE", label: "分类区"}
    ]);
    const RESELECT_SOURCE = "此任务不再使用全局机器人仓库，请在「原料来源」步骤里重新选择原材料来源";
    const SELECT_EMPTY_BOX_SOURCE = "请在「打包空盒」步骤里选择打包空盒来源";
    const VALID_SOURCE_KINDS = new Set(SOURCE_KINDS.map((item) => item.kind));
    const runLabels = Object.freeze({
        QUEUED: "排队中",
        RUNNING: "运行中",
        WAITING: "运行中",
        INTERRUPTING: "正在停止",
        INTERRUPTION_FAILED: "收尾失败"
    });
    const ROUTE_LABELS = Object.freeze([
        ["target", "目标箱"],
        ["sources", "累计退回原料区"],
        ["robotWarehouse", "机器人仓库"],
        ["overflow", "溢出点"],
        ["inventory", "留包"]
    ]);

    /** @param {object} task @returns {boolean} */
    function isRestockTask(task) {
        const step = task?.steps?.[0];
        return task?.steps?.length === 1 && step?.moduleId === moduleId;
    }

    /** @returns {object} */
    function defaultDraft() {
        return {
            targetRefs: [],
            sources: [],
            workMode: "AREA",
            workAreaRef: "",
            craftingTableRef: "",
            stonecutterRef: "",
            craftingStandRef: "",
            stonecutterStandRef: "",
            boxPlacementAreaRef: "",
            maxBoxes: 3,
            totalBoxes: 9,
            refreshMinutes: 30,
            staged: false,
            boxStages: [9, 18, 27],
            continuous: false,
            emptyBoxSourceRef: "",
            overflowRef: ""
        };
    }

    /** @param {unknown} raw @returns {string[]} */
    function parseTargetRefs(raw) {
        if (raw === undefined || raw === null || raw === "") return [];
        const parsed = typeof raw === "string" ? JSON.parse(raw) : raw;
        if (!Array.isArray(parsed) || parsed.some((v) => typeof v !== "string" || !v.trim())) {
            throw new Error("补货目标格式无效");
        }
        return [...new Set(parsed.map((v) => v.trim()))];
    }

    /** @param {unknown} raw @returns {Array<{kind: string, ref: string}>} */
    function parseSources(raw) {
        if (raw === undefined || raw === null || raw === "") {
            return [];
        }
        const parsed = typeof raw === "string" ? JSON.parse(raw) : raw;
        if (!Array.isArray(parsed)) {
            throw new Error("原材料来源格式无效");
        }
        const sources = [];
        for (const entry of parsed) {
            let kind = String(entry?.kind || "").trim();
            const ref = String(entry?.ref || "").trim();
            if (kind === "ROBOT_WAREHOUSE") {
                if (!ref) continue;
                kind = {coordinate: "CHEST", region: "REGION", warehouse: "WAREHOUSE"}[ref.split(":")[0]];
            }
            if (!VALID_SOURCE_KINDS.has(kind)) throw new Error("原材料来源类型无效");
            sources.push({kind, ref});
        }
        return sources;
    }

    function validLimit(n) {
        return Number.isSafeInteger(n) && n >= 1 && n <= 2147483647;
    }

    function validStages(stages) {
        return Array.isArray(stages) && stages.length > 0 && stages.every((n, i) =>
            Number.isSafeInteger(n) && n > (i ? stages[i - 1] : 0) && n <= 2147483647);
    }

    /** @param {object} [parameters] @returns {object} */
    function settings(parameters = {}) {
        const base = defaultDraft();
        if (!parameters || typeof parameters !== "object") return base;
        const workAreaRef = String(parameters.workAreaRef || "").trim();
        const craftingTableRef = String(parameters.craftingTableRef || "").trim();
        const stonecutterRef = String(parameters.stonecutterRef || "").trim();
        const craftingStandRef = String(parameters.craftingStandRef || "").trim();
        const stonecutterStandRef = String(parameters.stonecutterStandRef || "").trim();
        const workMode = workAreaRef
            ? "AREA"
            : (craftingTableRef || stonecutterRef ? "STATIONS" : "AREA");
        const parsedMax = parameters.maxBoxes === undefined || parameters.maxBoxes === ""
            ? base.maxBoxes : Number(parameters.maxBoxes);
        return {
            targetRefs: parseTargetRefs(parameters.targetRefs),
            sources: parseSources(parameters.sources),
            workMode,
            workAreaRef,
            craftingTableRef,
            stonecutterRef,
            craftingStandRef,
            stonecutterStandRef,
            boxPlacementAreaRef: String(parameters.boxPlacementAreaRef || "").trim(),
            maxBoxes: Number.isSafeInteger(parsedMax) && parsedMax >= 1 ? parsedMax : base.maxBoxes,
            totalBoxes: Number(parameters.totalBoxes ?? base.totalBoxes),
            refreshMinutes: Number(parameters.refreshMinutes ?? base.refreshMinutes),
            staged: parameters.boxStages !== undefined,
            boxStages: parameters.boxStages === undefined ? base.boxStages : JSON.parse(parameters.boxStages),
            continuous: parameters.continuous === "true",
            emptyBoxSourceRef: String(parameters.emptyBoxSourceRef || "").trim(),
            overflowRef: String(parameters.overflowRef || "").trim()
        };
    }

    /** @param {object} draft @returns {object} */
    function parameters(draft) {
        const targetRefs = Array.isArray(draft?.targetRefs)
            ? [...new Set(draft.targetRefs.map((v) => String(v || "").trim()).filter(Boolean))]
            : [];
        if (!targetRefs.length) {
            throw new Error("请至少选择一个补货目标分类区");
        }
        const rawSources = Array.isArray(draft?.sources) ? draft.sources : [];
        if (!rawSources.length) {
            throw new Error("请至少添加一个原材料来源");
        }
        const sources = rawSources.map((entry) => {
            const kind = String(entry?.kind || "").trim();
            const ref = String(entry?.ref || "").trim();
            if (!VALID_SOURCE_KINDS.has(kind)) {
                throw new Error("存在无效的原材料来源类型");
            }
            if (!ref) {
                const meta = SOURCE_KINDS.find((item) => item.kind === kind);
                throw new Error(`请选择「${meta?.label || kind}」对应的位置`);
            }
            return {kind, ref};
        });
        const maxBoxes = Number(draft?.maxBoxes);
        if (!validLimit(maxBoxes)) {
            throw new Error("单种合成上限需为正整数");
        }
        const totalBoxes = Number(draft?.totalBoxes ?? 9);
        if (!validLimit(totalBoxes)) {
            throw new Error("每轮总上限需为正整数");
        }
        const refreshMinutes = Number(draft?.refreshMinutes ?? 30);
        if (!validLimit(refreshMinutes)) throw new Error("原料刷新间隔需为正整数");
        const workMode = draft?.workMode === "STATIONS" ? "STATIONS" : "AREA";
        const out = {
            targetRefs: JSON.stringify(targetRefs),
            sources: JSON.stringify(sources),
            maxBoxes: String(maxBoxes),
            totalBoxes: String(totalBoxes),
            refreshMinutes: String(refreshMinutes)
        };
        if (draft.continuous) out.continuous = "true";
        if (draft.staged) {
            if (!validStages(draft.boxStages)) throw new Error("阶段盒数必须是依次递增的正整数");
            out.boxStages = JSON.stringify(draft.boxStages);
        }
        if (workMode === "AREA") {
            const areaRef = String(draft?.workAreaRef || "").trim();
            if (!areaRef) {
                throw new Error("请选择工作区范围");
            }
            out.workAreaRef = areaRef;
        } else {
            const craftingTableRef = String(draft?.craftingTableRef || "").trim();
            const stonecutterRef = String(draft?.stonecutterRef || "").trim();
            const craftingStandRef = String(draft?.craftingStandRef || "").trim();
            const stonecutterStandRef = String(draft?.stonecutterStandRef || "").trim();
            if (!craftingTableRef && !stonecutterRef) {
                throw new Error("单独指定工位时，工作台与切石机至少选择一个");
            }
            if (craftingStandRef && !craftingTableRef) {
                throw new Error("指定工作台站位前请先选择工作台坐标");
            }
            if (stonecutterStandRef && !stonecutterRef) {
                throw new Error("指定切石机站位前请先选择切石机坐标");
            }
            if (craftingTableRef) out.craftingTableRef = craftingTableRef;
            if (stonecutterRef) out.stonecutterRef = stonecutterRef;
            if (craftingStandRef) out.craftingStandRef = craftingStandRef;
            if (stonecutterStandRef) out.stonecutterStandRef = stonecutterStandRef;
        }
        const boxPlacementAreaRef = String(draft?.boxPlacementAreaRef || "").trim();
        if (boxPlacementAreaRef) out.boxPlacementAreaRef = boxPlacementAreaRef;
        const emptyBoxSourceRef = String(draft?.emptyBoxSourceRef || "").trim();
        if (!emptyBoxSourceRef) throw new Error(SELECT_EMPTY_BOX_SOURCE);
        out.emptyBoxSourceRef = emptyBoxSourceRef;
        const overflowRef = String(draft?.overflowRef || "").trim();
        if (overflowRef) out.overflowRef = overflowRef;
        return out;
    }

    /** @param {string[]} saved @param {string[]} selected @returns {string[]} */
    function selectionOrder(saved, selected) {
        return [...saved.filter((v) => selected.includes(v)),
            ...selected.filter((v) => !saved.includes(v))];
    }

    /** @param {object} draft @returns {object} */
    function schedulePayload({mode, time, zoneId, intervalMinutes}) {
        if (mode === "DAILY") {
            return {mode, time, zoneId};
        }
        if (mode === "INTERVAL") {
            if (!Number.isSafeInteger(intervalMinutes) || intervalMinutes < 1
                    || intervalMinutes > 2147483647) {
                throw new Error("请输入有效的正整数时间间隔");
            }
            return {mode, intervalMinutes};
        }
        return {mode: "MANUAL"};
    }

    /**
     * @param {boolean} scheduled
     * @param {boolean} scheduleEnabled
     * @param {string|null} runState
     * @returns {{checked: boolean, stopping: boolean, label: string}}
     */
    function taskSwitch(scheduled, scheduleEnabled, runState) {
        const label = Object.hasOwn(runLabels, runState) ? runLabels[runState] : "";
        const stopping = runState === "INTERRUPTING" || runState === "INTERRUPTION_FAILED";
        return {
            checked: scheduled ? scheduleEnabled : Boolean(label) && !stopping,
            stopping,
            label: label || (scheduled && scheduleEnabled ? "已启用" : "已暂停")
        };
    }

    /** @param {string} itemId @returns {string} */
    function shortItemName(itemId) {
        const text = String(itemId || "").trim();
        return text.startsWith("minecraft:") ? text.slice("minecraft:".length) : text;
    }

    /** @param {string} itemId @returns {string} */
    function baseItemId(itemId) {
        const text = String(itemId || "").trim();
        const at = text.indexOf("@");
        return at >= 0 ? text.slice(0, at) : text;
    }

    /**
     * @param {string} itemId
     * @param {object|null|undefined} savedNames
     * @param {Map<string, string>} [fallbackNames]
     * @returns {string}
     */
    function resolveItemName(itemId, savedNames, fallbackNames = new Map()) {
        const raw = String(itemId || "").trim();
        if (!raw) return "目标箱";
        const base = baseItemId(raw);
        if (savedNames && typeof savedNames === "object") {
            const direct = String(savedNames[raw] || "").trim();
            if (direct) return direct;
            const fromBase = String(savedNames[base] || "").trim();
            if (fromBase) return fromBase;
        }
        if (fallbackNames instanceof Map) {
            const mapped = fallbackNames.get(raw) || fallbackNames.get(base);
            if (mapped) return mapped;
        }
        return shortItemName(base);
    }

    /**
     * @param {object|null|undefined} map
     * @param {string} unit
     * @param {object|null|undefined} savedNames
     * @param {Map<string, string>} [fallbackNames]
     * @returns {string}
     */
    function formatItemCounts(map, unit, savedNames, fallbackNames = new Map()) {
        if (!map || typeof map !== "object") return "";
        const parts = [];
        for (const [itemId, count] of Object.entries(map)) {
            const n = Number(count);
            if (!Number.isFinite(n) || n <= 0) continue;
            parts.push(`${resolveItemName(itemId, savedNames, fallbackNames)} ${n} ${unit}`);
        }
        return parts.join("、");
    }

    /**
     * @param {string} label
     * @param {object|null|undefined} routed
     * @param {object|null|undefined} savedNames
     * @param {Map<string, string>} [fallbackNames]
     * @returns {{label: string, entries: Array<{stage: string, text: string}>} | null}
     */
    function buildRoutedSection(label, routed, savedNames, fallbackNames = new Map()) {
        if (!routed || typeof routed !== "object") return null;
        const entries = [];
        for (const [key, stageLabel] of ROUTE_LABELS) {
            const text = formatItemCounts(routed[key], "件", savedNames, fallbackNames);
            if (text) entries.push({stage: stageLabel, text});
        }
        return entries.length ? {label, entries} : null;
    }

    /**
     * @param {string} reason
     * @returns {{key: string, label: string, tone: string, order: number}}
     */
    function classifySkipReason(reason) {
        const text = String(reason || "").trim();
        if (/没有可用工位配方|没有可用工位/.test(text)) {
            return {key: "no-recipe", label: "无可用工位配方", tone: "muted", order: 4};
        }
        if (/空盒|未取到|不一致|空间变化|失败|异常|核对|无法完成一小批/.test(text)) {
            return {key: "issue", label: "异常或缺少空盒", tone: "warning", order: 0};
        }
        if (/原料不足|缺料|无法制作|不足一整盒/.test(text)) {
            return {key: "shortage", label: "原料不足", tone: "warning", order: 1};
        }
        if (/库存未知|无法确认|核实/.test(text)) {
            return {key: "verify", label: "库存待核实", tone: "neutral", order: 2};
        }
        if (/已满|额度|上限|按缓存跳过|现场盘点跳过|没有可直接交付/.test(text)) {
            return {key: "capacity", label: "箱满或额度已满", tone: "neutral", order: 3};
        }
        return {key: "other", label: "其他跳过", tone: "neutral", order: 5};
    }

    /**
     * @param {object} saved
     * @param {Map<string, string>} [fallbackNames]
     * @returns {Array<{itemId: string, name: string, items: number, boxes: number, countText: string}>}
     */
    function buildRestockedRows(saved, fallbackNames = new Map()) {
        const itemsMap = saved?.restockedItems && typeof saved.restockedItems === "object"
            ? saved.restockedItems : {};
        const boxesMap = saved?.restockedBoxes && typeof saved.restockedBoxes === "object"
            ? saved.restockedBoxes : {};
        const ids = [];
        const seen = new Set();
        for (const id of [...Object.keys(itemsMap), ...Object.keys(boxesMap)]) {
            if (seen.has(id)) continue;
            seen.add(id);
            ids.push(id);
        }
        const rows = [];
        for (const itemId of ids) {
            const items = Number(itemsMap[itemId] || 0);
            const boxes = Number(boxesMap[itemId] || 0);
            const validItems = Number.isFinite(items) && items > 0 ? items : 0;
            const validBoxes = Number.isFinite(boxes) && boxes > 0 ? boxes : 0;
            if (!validItems && !validBoxes) continue;
            const countText = validBoxes && validItems
                ? `${validBoxes} 盒（${validItems} 件）`
                : validBoxes
                    ? `${validBoxes} 盒`
                    : `${validItems} 件`;
            rows.push({
                itemId,
                name: resolveItemName(itemId, saved?.itemNames, fallbackNames),
                items: validItems,
                boxes: validBoxes,
                countText
            });
        }
        return rows;
    }

    /**
     * @param {Array<object>} skippedTargets
     * @param {object|null|undefined} savedNames
     * @param {Map<string, string>} [zoneNames]
     * @param {Map<string, string>} [fallbackNames]
     * @returns {Array<{key: string, label: string, tone: string, order: number, count: number, items: Array<object>}>}
     */
    function buildSkipGroups(skippedTargets, savedNames, zoneNames = new Map(), fallbackNames = new Map()) {
        if (!Array.isArray(skippedTargets) || !skippedTargets.length) return [];
        const buckets = new Map();
        for (const skip of skippedTargets) {
            if (!skip || typeof skip !== "object") continue;
            const reason = String(skip.reason || "已跳过").trim();
            const bucket = classifySkipReason(reason);
            let group = buckets.get(bucket.key);
            if (!group) {
                group = {...bucket, count: 0, items: []};
                buckets.set(bucket.key, group);
            }
            const zoneName = zoneNames.get("category-zone:" + skip.categoryZoneId)
                || zoneNames.get(String(skip.categoryZoneId || "")) || "";
            const itemName = skip.itemId
                ? resolveItemName(skip.itemId, savedNames, fallbackNames) : "目标箱";
            group.count += 1;
            group.items.push({
                zoneName,
                itemId: String(skip.itemId || ""),
                itemName,
                reason
            });
        }
        return [...buckets.values()].sort((a, b) => a.order - b.order);
    }

    /**
     * @param {object} saved
     * @param {Array<object>} restockedRows
     * @param {boolean} failed
     * @returns {string}
     */
    function buildCompactHeadline(saved, restockedRows, failed) {
        const summary = String(saved?.summary || "").trim();
        if (failed && summary) return summary;
        const totalItems = restockedRows.reduce((sum, row) => sum + row.items, 0);
        const totalBoxes = restockedRows.reduce((sum, row) => sum + row.boxes, 0);
        const quotaMatch = summary.match(/本轮合成\s*(\d+)\s*\/\s*(\d+)\s*盒/);
        const quotaText = quotaMatch ? `${quotaMatch[1]}/${quotaMatch[2]} 盒` : "";
        if (restockedRows.length) {
            const previewNames = restockedRows.slice(0, 3).map((row) => row.name).join("、");
            const preview = restockedRows.length > 3
                ? `${previewNames} 等 ${restockedRows.length} 种` : previewNames;
            const amount = totalItems > 0
                ? `已补 ${totalItems} 件`
                : `已补 ${totalBoxes} 盒`;
            const head = quotaText ? `${amount} · ${quotaText}` : amount;
            return `${head}（${preview}）`;
        }
        if (summary) {
            const firstClause = summary.split(/[；;。\n]/)[0].trim();
            return firstClause || summary;
        }
        return "补货完成";
    }

    /**
     * @param {object|null|undefined} task
     * @param {object|null|undefined} latestRun
     * @param {Map<string, string>} [zoneNames]
     * @param {Map<string, string>} [fallbackNames]
     * @returns {object | null}
     */
    function formatResultCard(task, latestRun, zoneNames = new Map(), fallbackNames = new Map()) {
        const cleanMessage = String(latestRun?.message || "")
            .replace(/^第 [\d.]+ 步（[^）]+）执行失败[:：]\s*/, "")
            .trim();
        if (latestRun && (latestRun.state === "RUNNING" || latestRun.state === "WAITING"
                || latestRun.state === "INTERRUPTING"
                || latestRun.state === "INTERRUPTION_FAILED")) {
            const headline = latestRun.state === "INTERRUPTING"
                ? (cleanMessage || "正在回收盒子并安全停止…")
                : latestRun.state === "INTERRUPTION_FAILED"
                    ? (cleanMessage ? `停止失败：${cleanMessage}` : "停止失败，请检查现场")
                    : (cleanMessage || (latestRun.state === "WAITING" ? "等待确认中…" : "正在补货…"));
            return {
                headline,
                compactHeadline: headline,
                tone: latestRun.state === "INTERRUPTION_FAILED" ? "error" : "active",
                badges: [],
                metaTags: [],
                restockedRows: [],
                routedSections: [],
                skipGroups: [],
                totalSkipped: 0,
                hasDetails: false
            };
        }

        const saved = task?.lastRestockResult || null;
        const matchesLatest = Boolean(saved) && (!latestRun || !saved.runId
            || saved.runId === latestRun.runId);
        if (matchesLatest) {
            const failed = latestRun?.state === "FAILED"
                || /待回收|核对|失败/.test(String(saved.summary || ""));
            const restockedRows = buildRestockedRows(saved, fallbackNames);
            const metaTags = [];
            if (saved.usedMultiLevelCrafting) metaTags.push("已触发多级合成");
            if (Number(saved.reusedSourceBoxes) > 0) {
                metaTags.push(`复用原料盒 ${saved.reusedSourceBoxes} 只`);
            }
            if (saved.reachedBoxLimit) metaTags.push("已达合成上限");
            const routedSections = [
                buildRoutedSection("超产去向", saved.surplus, saved.itemNames, fallbackNames),
                buildRoutedSection("副产物去向", saved.byproducts, saved.itemNames, fallbackNames)
            ].filter(Boolean);
            const skipGroups = buildSkipGroups(
                saved.skippedTargets, saved.itemNames, zoneNames, fallbackNames
            );
            const totalSkipped = skipGroups.reduce((sum, group) => sum + group.count, 0);
            const badges = [];
            const issueGroup = skipGroups.find((g) => g.key === "issue");
            const shortageGroup = skipGroups.find((g) => g.key === "shortage");
            if (issueGroup) badges.push({label: `异常 ${issueGroup.count} 项`, tone: "warning"});
            if (shortageGroup) badges.push({label: `缺料 ${shortageGroup.count} 项`, tone: "warning"});
            const headline = String(saved.summary || "").trim()
                || (restockedRows.length
                    ? `补货完成：${restockedRows.map((r) => `${r.name} ${r.countText}`).join("、")}`
                    : "补货完成");
            const compactHeadline = buildCompactHeadline(saved, restockedRows, failed);
            const hasDetails = Boolean(
                restockedRows.length || metaTags.length || routedSections.length
                || totalSkipped || (headline && headline !== compactHeadline)
            );
            return {
                headline,
                compactHeadline,
                tone: failed ? "error" : "idle",
                badges,
                metaTags,
                restockedRows,
                routedSections,
                skipGroups,
                totalSkipped,
                hasDetails
            };
        }

        if (latestRun) {
            const state = latestRun.state;
            const prefix = state === "FAILED" ? "补货失败"
                : state === "CANCELLED" ? "已取消补货"
                : state === "SKIPPED" ? "已跳过"
                : state === "PREEMPTED" ? "已中断"
                : "补货完成";
            const headline = cleanMessage ? `${prefix}：${cleanMessage}` : prefix;
            return {
                headline,
                compactHeadline: headline,
                tone: state === "FAILED" ? "error" : "idle",
                badges: [],
                metaTags: [],
                restockedRows: [],
                routedSections: [],
                skipGroups: [],
                totalSkipped: 0,
                hasDetails: false
            };
        }
        return null;
    }

    /** @param {number} minutes @returns {string} */
    function intervalLabel(minutes) {
        return minutes % 60 === 0 ? "每隔 " + minutes / 60 + " 小时"
            : "每隔 " + minutes + " 分钟";
    }

    /**
     * @param {object} draft
     * @param {object|null|undefined} schedule
     * @param {Map<string, string>} [names]
     * @returns {{supply: string, work: string, quota: string, limits: string, schedule: string}}
     */
    function summarizeSections(draft, schedule, names = new Map()) {
        const nameOf = (ref) => names.get(ref) || "已失效位置";
        const targets = Array.isArray(draft?.targetRefs)
            ? draft.targetRefs.map((v) => String(v || "").trim()).filter(Boolean)
            : [];
        const targetText = !targets.length
            ? "未选择目标"
            : targets.length === 1
                ? nameOf(targets[0])
                : targets.length === 2
                    ? `${nameOf(targets[0])}、${nameOf(targets[1])}`
                    : `${nameOf(targets[0])}、${nameOf(targets[1])} 等 ${targets.length} 个${targets.some(ref => ref.startsWith("folder:")) ? "目标" : "分类区"}`;

        const sources = Array.isArray(draft?.sources) ? draft.sources : [];
        const sourceLabel = (entry) => {
            const kind = String(entry?.kind || "").trim();
            const ref = String(entry?.ref || "").trim();
            const meta = SOURCE_KINDS.find((item) => item.kind === kind);
            return ref ? nameOf(ref) : `未选${meta?.label || "来源"}`;
        };
        const hasMissingSource = sources.some((entry) => !String(entry?.ref || "").trim());
        const sourceText = !sources.length
            ? "未添加原料来源"
            : sources.length === 1
                ? sourceLabel(sources[0])
                : `${sourceLabel(sources[0])} 等 ${sources.length} 个来源${hasMissingSource ? "（待补全）" : ""}`;

        const workMode = draft?.workMode === "STATIONS" ? "STATIONS" : "AREA";
        let workMain = "";
        let workReady = false;
        if (workMode === "STATIONS") {
            const stations = [];
            if (draft?.craftingTableRef) stations.push(`工作台：${nameOf(draft.craftingTableRef)}`);
            if (draft?.stonecutterRef) stations.push(`切石机：${nameOf(draft.stonecutterRef)}`);
            workReady = stations.length > 0;
            workMain = workReady ? stations.join(" · ") : "未指定工位";
        } else {
            workReady = Boolean(String(draft?.workAreaRef || "").trim());
            workMain = workReady ? `工作区：${nameOf(draft.workAreaRef)}` : "未选择工作区范围";
        }
        const boxRef = String(draft?.boxPlacementAreaRef || "").trim();
        const workText = boxRef ? `${workMain} · 放盒：${nameOf(boxRef)}` : workMain;

        const max = Number(draft?.maxBoxes);
        const total = Number(draft?.totalBoxes ?? 9);
        const quota = [max, total].every(validLimit)
            ? `单种 ${max} 盒 · 每轮 ${total} 盒${draft?.continuous ? " · 连续" : ""}` : "请检查合成上限";
        const emptyRef = String(draft?.emptyBoxSourceRef || "").trim();
        const overflowRef = String(draft?.overflowRef || "").trim();
        const limitsParts = [
            draft?.staged ? (validStages(draft.boxStages)
                ? "阶段 " + draft.boxStages.join(" → ") + " 盒" : "请检查阶段盒数") : "按顺序补满",
            emptyRef ? `空盒：${nameOf(emptyRef)}` : "未选择打包空盒来源",
            overflowRef ? `溢出：${nameOf(overflowRef)}` : ""
        ].filter(Boolean);

        const scheduleMode = schedule?.mode || "MANUAL";
        let scheduleText = "仅手动";
        if (scheduleMode === "DAILY") {
            scheduleText = schedule?.time ? `每天 ${schedule.time}` : "每天固定时间（未设时间）";
        } else if (scheduleMode === "INTERVAL") {
            const minutes = Number(schedule?.intervalMinutes);
            scheduleText = Number.isSafeInteger(minutes) && minutes >= 1
                ? intervalLabel(minutes) : "每隔指定时长（未设间隔）";
        }

        return {
            supply: `${targetText} · ${sourceText}`,
            work: workText,
            quota,
            limits: limitsParts.join(" · "),
            schedule: scheduleText
        };
    }

    /**
     * @param {object} draft
     * @param {object|null|undefined} schedule
     * @returns {"supply" | "work" | "quota" | "limits" | "schedule" | null}
     */
    function invalidSection(draft, schedule) {
        const targets = Array.isArray(draft?.targetRefs)
            ? draft.targetRefs.map((v) => String(v || "").trim()).filter(Boolean)
            : [];
        const sources = Array.isArray(draft?.sources) ? draft.sources : [];
        if (!targets.length || !sources.length) return "supply";
        for (const entry of sources) {
            const kind = String(entry?.kind || "").trim();
            const ref = String(entry?.ref || "").trim();
            if (!VALID_SOURCE_KINDS.has(kind)) return "supply";
            if (!ref) return "supply";
        }
        const workMode = draft?.workMode === "STATIONS" ? "STATIONS" : "AREA";
        if (workMode === "AREA") {
            if (!String(draft?.workAreaRef || "").trim()) return "work";
        } else {
            const ct = String(draft?.craftingTableRef || "").trim();
            const sc = String(draft?.stonecutterRef || "").trim();
            const ctStand = String(draft?.craftingStandRef || "").trim();
            const scStand = String(draft?.stonecutterStandRef || "").trim();
            if ((!ct && !sc) || (ctStand && !ct) || (scStand && !sc)) return "work";
        }
        const max = Number(draft?.maxBoxes);
        if (!validLimit(max) || !validLimit(Number(draft.totalBoxes ?? 9))
                || !validLimit(Number(draft.refreshMinutes ?? 30))) return "quota";
        if (draft.staged && !validStages(draft.boxStages)) return "limits";
        if (!String(draft.emptyBoxSourceRef || "").trim()) return "limits";
        if (schedule?.mode === "DAILY" && !String(schedule?.time || "").trim()) return "schedule";
        if (schedule?.mode === "INTERVAL") {
            const minutes = Number(schedule?.intervalMinutes);
            if (!Number.isSafeInteger(minutes) || minutes < 1 || minutes > 2147483647) {
                return "schedule";
            }
        }
        return null;
    }

    globalThis.StowlingCraftRestockModel = Object.freeze({
        moduleId,
        SOURCE_KINDS,
        isRestockTask,
        defaultDraft,
        settings,
        parameters,
        selectionOrder,
        schedulePayload,
        taskSwitch,
        formatResultCard,
        summarizeSections,
        invalidSection
    });
    if (typeof document === "undefined") return;

    const S = window.Stowling;
    const Settings = window.StowlingSettings;
    const Autosave = window.StowlingTaskAutosave;
    const endpoint = "/v1/tasks";
    /** @param {string} value @returns {HTMLElement} */
    const id = (value) => document.getElementById(value);
    const add = id("new-craft-restock-task");
    const draftCard = id("craft-restock-editor");
    const draftToggle = id("toggle-craft-restock-draft");
    const draftBody = id("craft-restock-draft-body");
    const form = id("craft-restock-form");
    const fieldset = form.querySelector("fieldset");
    const list = id("craft-restock-list");
    const targetsSelect = id("craft-restock-targets");
    const targetOrderNote = id("craft-restock-target-order");
    const sourcesContainer = id("craft-restock-sources-list");
    const addSourceButton = id("add-craft-restock-source");
    const workModeSelect = id("craft-restock-work-mode");
    const workAreaField = id("craft-restock-work-area-field");
    const workAreaSelect = id("craft-restock-work-area");
    const stationsField = id("craft-restock-stations-field");
    const craftingTableSelect = id("craft-restock-crafting-table");
    const craftingStandSelect = id("craft-restock-crafting-stand");
    const stonecutterSelect = id("craft-restock-stonecutter");
    const stonecutterStandSelect = id("craft-restock-stonecutter-stand");
    const boxPlacementSelect = id("craft-restock-box-area");
    const refreshInput = id("craft-restock-refresh-minutes");
    const totalBoxesInput = id("craft-restock-total-boxes");
    const maxBoxesInput = id("craft-restock-max-boxes");
    const strategy = id("craft-restock-strategy");
    const stageList = id("craft-restock-stage-list");
    const addStage = id("add-craft-restock-stage");
    let stageInputs = [];
    const continuousInput = id("craft-restock-continuous");
    const emptyBoxSelect = id("craft-restock-empty-box-source");
    const overflowSelect = id("craft-restock-overflow");
    const mode = id("craft-restock-schedule-mode");
    const time = id("craft-restock-daily-time");
    const interval = id("craft-restock-interval");
    const unit = id("craft-restock-interval-unit");
    const remove = id("delete-craft-restock-task");
    const message = id("craft-restock-message");
    const yieldSelect = id("craft-restock-yield");
    const cleanupDestination = id("craft-restock-cleanup-destination");
    const detailToggle = id("craft-restock-detail-toggle");
    const resultDrawer = id("craft-restock-result-drawer");
    let resultDrawerOpen = false;
    let resultDrawerSignature = "";
    const selects = window.StowlingTaskSelect?.create(form);
    const flow = window.StowlingTaskFlow?.create(id("craft-restock-flow-section"), {
        initialStep: "targets",
        onStepChange() {
            selects?.refresh(true);
        },
        onReset(stepKey) {
            if (!current || fieldset.disabled) return;
            if (stepKey === "overflow") {
                overflowSelect.value = "";
            } else if (stepKey === "schedule") {
                mode.value = "MANUAL";
            } else if (stepKey === "cleanup") {
                yieldSelect.value = "STAGE";
                cleanupDestination.value = "";
            } else {
                return;
            }
            markDirty();
        }
    });
    const browserZone = Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC";
    const savedCards = new Map();

    let formHost = draftBody;
    let selection = [];
    let draftSources = [];
    let resourcesData = {coordinates: [], regions: [], warehouses: [], categoryZones: [], catalog: {}};
    let categoryZoneNames = new Map();
    let resourceNames = new Map();
    let catalogItemNames = new Map();
    let catalogLoaded = false;
    const expandedResults = new Set();
    let nextTimes = new Map();
    let runStates = new Map();
    let recentRuns = [];
    let enabledSchedules = new Set();
    let pendingSwitch = null;
    let tasks = [];
    let schedules = {};
    let revision = "";
    let current = null;
    let ready = false;
    let loading = false;
    let busy = false;
    let saving = false;
    let switching = false;
    let editVersion = 0;
    const autosave = Autosave.create(form, save, () => busy || loading || saving || switching);
    const page = window.StowlingTaskEditor.create({
        source: "craft-restock", form, message,
        draftToggle, autosave, problem,
        expanded: () => current?.expanded,
        collapse() {
            current.expanded = false;
            controls();
        }
    });

    function scheduleError() {
        if (mode.value === "DAILY" && !time.value) return "请输入每天触发时间";
        if (mode.value === "INTERVAL" && interval.validity?.valid === false) return "请输入有效的正整数时间间隔";
        return "";
    }

    function problem(reason) {
        let text = reason;
        if (!text) {
            try {
                parameters(readDraftFromForm());
                text = scheduleError();
            } catch (error) {
                text = error.message;
            }
        }
        const missing = draftSources.findIndex(item => !item.ref);
        const refs = sourcesContainer.querySelectorAll(".craft-restock-source-ref");
        return page.locate(text, [
            [/补货目标|目标分类区/, targetsSelect],
            [/原料刷新间隔/, refreshInput],
            [/原料|原材料|对应的位置/, refs[missing] || refs[0] || addSourceButton],
            [/阶段盒数/, stageInputs.find((input, i) => !validStages([Number(input.value)])
                || i > 0 && Number(input.value) <= Number(stageInputs[i - 1].value)) || addStage],
            [/每轮总上限/, totalBoxesInput], [/单种合成上限/, maxBoxesInput], [/工作区/, workAreaSelect], [/放盒/, boxPlacementSelect],
            [/工作台|工位/, craftingTableSelect], [/切石机/, stonecutterSelect],
            [/空盒/, emptyBoxSelect], [/溢出/, overflowSelect], [/间隔/, interval], [/每天|触发时间/, time]
        ]);
    }

    const canView = () => (typeof S.canViewTask === "function"
        ? S.canViewTask("auto_craft_restock") : true);
    const canRun = () => (typeof S.canRunTask === "function"
        ? S.canRunTask("auto_craft_restock") : true);
    const canEdit = () => (typeof S.canEditTask === "function"
        ? S.canEditTask("auto_craft_restock") : true);
    const isAdmin = () => (typeof S.canManageRuntime === "function"
        ? S.canManageRuntime() : true);

    /** @param {object} run @returns {number} */
    function runTimestamp(run) {
        const value = Date.parse(String(run?.updatedAt || run?.startedAt || ""));
        return Number.isNaN(value) ? 0 : value;
    }

    /** @param {string} taskId @returns {object | null} */
    function latestRunFor(taskId) {
        let best = null;
        let bestTime = -1;
        for (const run of recentRuns) {
            if (!run || run.taskId !== taskId || run.state === "QUEUED") continue;
            const value = runTimestamp(run);
            if (!best || value >= bestTime) {
                best = run;
                bestTime = value;
            }
        }
        return best;
    }

    /** @param {object} coord @returns {string} */
    function coordDescription(coord) {
        const ref = "coordinate:" + coord.id;
        const folder = window.StowlingResourcePicker?.folderLabel?.(resourcesData.catalog || {}, ref) || "";
        const pos = `${coord.x}, ${coord.y}, ${coord.z}`;
        return folder ? `${folder} · ${pos}` : pos;
    }

    /** @param {string} kind @returns {string} */
    function sourcePanelFor(kind) {
        switch (kind) {
            case "CATEGORY_ZONE":
                return "category-zones";
            case "REGION":
                return "coordinate-regions";
            case "WAREHOUSE":
                return "warehouses";
            case "CHEST":
            default:
                return "coordinate-points";
        }
    }

    /** @param {string} kind @returns {Array<{value: string, label: string, description?: string}>} */
    function sourceOptionsFor(kind) {
        const coords = (resourcesData.coordinates || []).map((c) => ({
            value: "coordinate:" + c.id,
            label: c.name,
            description: coordDescription(c)
        }));
        const regions = (resourcesData.regions || []).map((r) => ({
            value: "region:" + r.id,
            label: r.name
        }));
        const warehouses = (resourcesData.warehouses || []).map((w) => ({
            value: "warehouse:" + w.id,
            label: w.name
        }));
        const zones = (resourcesData.categoryZones || []).map((z) => ({
            value: "category-zone:" + z.id,
            label: z.name
        }));
        switch (kind) {
            case "FOLDER":
                return window.StowlingResourcePicker.folderOptions(resourcesData,
                    ["category-zone", "region", "warehouse"]);
            case "CHEST":
                return coords;
            case "WAREHOUSE":
                return warehouses;
            case "REGION":
                return regions;
            case "CATEGORY_ZONE":
                return zones;
            default:
                return [];
        }
    }

    /** @param {HTMLSelectElement} select @param {Array<{value: string, label: string, description?: string}>} options
     * @param {string} selected @param {string} [placeholder] */
    function fillSelect(select, options, selected, placeholder = "") {
        select.replaceChildren();
        if (placeholder) {
            select.append(new Option(placeholder, ""));
        }
        const known = new Set();
        for (const item of options) {
            known.add(item.value);
            const option = new Option(item.label, item.value);
            if (item.description) option.dataset.description = item.description;
            select.append(option);
        }
        if (selected && !known.has(selected)) {
            select.append(new Option("已失效引用：" + selected, selected));
        }
        select.value = selected;
    }

    /** @returns {void} */
    function renderTargetOptions() {
        targetsSelect.replaceChildren();
        for (const [ref, label] of categoryZoneNames) {
            if (ref.startsWith("folder:")) targetsSelect.append(new Option(label, ref));
        }
        for (const zone of resourcesData.categoryZones || []) {
            targetsSelect.append(new Option(zone.name, "category-zone:" + zone.id));
        }
        for (const value of selection) {
            if (!categoryZoneNames.has(value)) {
                targetsSelect.append(new Option("已失效分类区：" + value, value));
            }
        }
        for (const option of targetsSelect.options) {
            option.selected = selection.includes(option.value);
            option.dataset.selectionOrder = String(selection.indexOf(option.value));
        }
        window.StowlingResourcePicker?.group(targetsSelect, undefined, "category-zones", false);
    }

    /** @returns {void} */
    function renderLocationSelects(draft) {
        const coords = (resourcesData.coordinates || []).map((c) => ({
            value: "coordinate:" + c.id,
            label: c.name,
            description: coordDescription(c)
        }));
        const regions = (resourcesData.regions || []).map((r) => ({
            value: "region:" + r.id,
            label: r.name
        }));
        const warehouses = (resourcesData.warehouses || []).map((w) => ({
            value: "warehouse:" + w.id,
            label: w.name
        }));
        const coordsAndRegions = [
            ...coords.map((c) => ({...c, label: `点位 · ${c.label}`})),
            ...regions.map((r) => ({...r, label: `区域 · ${r.label}`}))
        ];
        const overflowOptions = [
            ...coordsAndRegions,
            ...warehouses.map((w) => ({...w, label: `仓库 · ${w.label}`}))
        ];

        fillSelect(workAreaSelect, regions, draft.workAreaRef, "请选择工作区区域");
        fillSelect(craftingTableSelect, coords, draft.craftingTableRef, "不指定工作台");
        fillSelect(craftingStandSelect, coords, draft.craftingStandRef, "自动找站位");
        fillSelect(stonecutterSelect, coords, draft.stonecutterRef, "不指定切石机");
        fillSelect(stonecutterStandSelect, coords, draft.stonecutterStandRef, "自动找站位");
        fillSelect(boxPlacementSelect, regions, draft.boxPlacementAreaRef, "自动在工作区附近放盒");
        fillSelect(emptyBoxSelect, coordsAndRegions, draft.emptyBoxSourceRef, "请选择打包空盒来源");
        fillSelect(overflowSelect, overflowOptions, draft.overflowRef, "不指定额外溢出点");
        fillSelect(cleanupDestination, overflowOptions, draft.cleanupRef || "", "沿用溢出点");

        const Picker = window.StowlingResourcePicker;
        Picker?.group(workAreaSelect, undefined, "coordinate-regions", false);
        Picker?.group(craftingTableSelect, undefined, "coordinate-points", false);
        Picker?.group(craftingStandSelect, undefined, "coordinate-points", false);
        Picker?.group(stonecutterSelect, undefined, "coordinate-points", false);
        Picker?.group(stonecutterStandSelect, undefined, "coordinate-points", false);
        Picker?.group(boxPlacementSelect, undefined, "coordinate-regions", false);
        Picker?.group(emptyBoxSelect, undefined, "coordinate-points", false);
        Picker?.group(overflowSelect, undefined, "coordinate-points", false);
        Picker?.group(cleanupDestination, undefined, "coordinate-points", false);
    }

    /** @returns {void} */
    function stashDraft() {
        if (!current || current.task !== null || !current.localDraftId) return;
        const draft = readDraftFromForm();
        const scheduleDraft = readScheduleDraft();
        let missingText = "";
        try {
            parameters(draft);
            missingText = scheduleError();
        } catch (error) {
            missingText = String(error?.message || error || "尚有必选项未完成");
        }
        if (!missingText) return;
        window.StowlingTaskDrafts?.save({
            id: current.localDraftId,
            type: "craft-restock",
            name: "草稿 · 新建自动合成补货",
            kindLabel: "自动合成补货",
            missingText,
            data: {draft, scheduleDraft, yieldMode: id("craft-restock-yield").value}
        });
    }

    /** @returns {void} */
    function markDirty() {
        if (!current) return;
        editVersion += 1;
        current.dirty = true;
        stashDraft();
        page.changed();
        controls();
    }

    /** @returns {void} */
    function renderSourcesEditor() {
        sourcesContainer.replaceChildren();
        const disabled = fieldset.disabled;
        draftSources.forEach((source, index) => {
            const row = S.element("div", "craft-restock-source-row");
            const kindSelect = S.element("select", "craft-restock-source-kind");
            kindSelect.setAttribute("aria-label", `第 ${index + 1} 个原料来源类型`);
            for (const item of SOURCE_KINDS) {
                kindSelect.append(new Option(item.label, item.kind));
            }
            kindSelect.value = source.kind;
            kindSelect.disabled = disabled;

            const refSelect = S.element("select", "craft-restock-source-ref");
            if (refSelect.dataset) refSelect.dataset.resourcePicker = "true";
            refSelect.setAttribute("aria-label", `第 ${index + 1} 个原料来源位置`);
            const options = sourceOptionsFor(source.kind);
            fillSelect(refSelect, options, source.ref, "请选择位置");
            refSelect.disabled = disabled;

            const removeBtn = S.element("button", "ghost compact craft-restock-source-remove", "移除");
            removeBtn.type = "button";
            removeBtn.disabled = disabled || draftSources.length <= 1;
            removeBtn.addEventListener("click", () => {
                if (draftSources.length <= 1) return;
                draftSources.splice(index, 1);
                renderSourcesEditor();
                markDirty();
            });

            kindSelect.addEventListener("change", () => {
                draftSources[index] = {kind: kindSelect.value, ref: ""};
                renderSourcesEditor();
                markDirty();
            });
            refSelect.addEventListener("change", () => {
                draftSources[index] = {...draftSources[index], ref: refSelect.value};
                markDirty();
            });

            row.append(kindSelect, refSelect, removeBtn);
            sourcesContainer.append(row);
            window.StowlingResourcePicker?.group(refSelect, undefined,
                sourcePanelFor(source.kind), false);
        });
    }

    function renderStages(values) {
        stageList.replaceChildren();
        stageInputs = values.map((value, i) => {
            const row = S.element("div", "craft-restock-stage-row");
            const input = S.element("input");
            input.type = "number";
            input.min = "1";
            input.max = "2147483647";
            input.step = "1";
            input.value = String(value);
            input.id = "craft-restock-stage-" + i;
            const label = S.element("label", "", `第 ${i + 2} 阶段`);
            label.htmlFor = input.id;
            input.setAttribute("aria-label", label.textContent + "累计盒数");
            const remove = S.element("button", "ghost compact", "移除");
            remove.type = "button";
            remove.disabled = values.length === 1;
            remove.setAttribute("aria-label", "移除" + label.textContent);
            remove.addEventListener("click", () => {
                renderStages(stageInputs.filter(el => el !== input).map(el => el.value));
                markDirty();
            });
            row.append(label, input, S.element("span", "", "盒"), remove);
            stageList.append(row);
            return input;
        });
    }

    /** @returns {object} */
    function readScheduleDraft() {
        return {
            mode: mode.value || "MANUAL",
            time: time.value,
            zoneId: current?.zone || browserZone,
            intervalMinutes: Number(interval.value) * Number(unit.value)
        };
    }

    /**
     * @param {object} draft
     * @param {object|null|undefined} schedule
     * @returns {"targets" | "sources" | "work" | "strategy" | "emptyBox" | "schedule" | null}
     */
    function invalidStep(draft, schedule) {
        const targets = Array.isArray(draft?.targetRefs)
            ? draft.targetRefs.map((v) => String(v || "").trim()).filter(Boolean)
            : [];
        if (!targets.length) return "targets";
        const sources = Array.isArray(draft?.sources) ? draft.sources : [];
        if (!sources.length || sources.some((entry) => !VALID_SOURCE_KINDS.has(String(entry?.kind || "").trim())
                || !String(entry?.ref || "").trim())) {
            return "sources";
        }
        if (!validLimit(Number(draft?.refreshMinutes ?? 30))) return "sources";
        const workMode = draft?.workMode === "STATIONS" ? "STATIONS" : "AREA";
        if (workMode === "AREA") {
            if (!String(draft?.workAreaRef || "").trim()) return "work";
        } else {
            const ct = String(draft?.craftingTableRef || "").trim();
            const sc = String(draft?.stonecutterRef || "").trim();
            const ctStand = String(draft?.craftingStandRef || "").trim();
            const scStand = String(draft?.stonecutterStandRef || "").trim();
            if ((!ct && !sc) || (ctStand && !ct) || (scStand && !sc)) return "work";
        }
        if (!validLimit(Number(draft?.maxBoxes)) || !validLimit(Number(draft?.totalBoxes ?? 9))
                || (draft?.staged && !validStages(draft?.boxStages))) {
            return "strategy";
        }
        if (!String(draft?.emptyBoxSourceRef || "").trim()) return "emptyBox";
        if (schedule?.mode === "DAILY" && !String(schedule?.time || "").trim()) return "schedule";
        if (schedule?.mode === "INTERVAL") {
            const minutes = Number(schedule?.intervalMinutes);
            if (!Number.isSafeInteger(minutes) || minutes < 1 || minutes > 2147483647) return "schedule";
        }
        return null;
    }

    /** @returns {void} */
    function renderFlow() {
        if (!flow) return;
        const draft = readDraftFromForm();
        const scheduleDraft = readScheduleDraft();
        const nameOf = (ref) => resourceNames.get(ref) || categoryZoneNames.get(ref) || "已失效位置";
        const targets = draft.targetRefs || [];
        const targetMissing = !targets.length;
        const targetVal = targetMissing
            ? "尚未选择分类区"
            : targets.length === 1
                ? nameOf(targets[0])
                : `${nameOf(targets[0])} 等 ${targets.length} 项`;

        const sources = draft.sources || [];
        const refreshOk = validLimit(Number(draft.refreshMinutes ?? 30));
        const sourceMissing = !sources.length || sources.some((s) => !String(s?.ref || "").trim()) || !refreshOk;
        const sourceVal = !sources.length
            ? "未添加原料来源"
            : sources.some((s) => !String(s?.ref || "").trim())
                ? "尚有来源未选位置"
                : !refreshOk
                    ? "请检查刷新间隔"
                    : `${sources.length} 个来源 · 每 ${draft.refreshMinutes} 分刷新`;

        const workMode = draft.workMode === "STATIONS" ? "STATIONS" : "AREA";
        let workMissing = false;
        let workVal = "";
        if (workMode === "STATIONS") {
            const stations = [];
            if (draft.craftingTableRef) stations.push(`工作台`);
            if (draft.stonecutterRef) stations.push(`切石机`);
            workMissing = !stations.length
                || Boolean(draft.craftingStandRef && !draft.craftingTableRef)
                || Boolean(draft.stonecutterStandRef && !draft.stonecutterRef);
            workVal = stations.length ? stations.join(" + ") : "未指定工位";
        } else {
            workMissing = !draft.workAreaRef;
            workVal = draft.workAreaRef ? nameOf(draft.workAreaRef) : "未选工作区";
        }
        if (!workMissing && draft.boxPlacementAreaRef) workVal += " · 已定放盒地";

        const maxOk = validLimit(Number(draft.maxBoxes));
        const totalOk = validLimit(Number(draft.totalBoxes ?? 9));
        const stagesOk = !draft.staged || validStages(draft.boxStages);
        const strategyMissing = !maxOk || !totalOk || !stagesOk;
        const strategyVal = !maxOk || !totalOk
            ? "请检查合成上限"
            : !stagesOk
                ? "请检查阶段盒数"
                : draft.staged
                    ? `阶段(${draft.boxStages.join("/")}盒) · 单${draft.maxBoxes}/总${draft.totalBoxes}`
                    : `顺序补满 · 单${draft.maxBoxes}/总${draft.totalBoxes}盒`;

        const emptyMissing = !draft.emptyBoxSourceRef;
        const emptyVal = draft.emptyBoxSourceRef ? nameOf(draft.emptyBoxSourceRef) : "尚未选择空盒来源";

        const hasOverflow = Boolean(draft.overflowRef);
        const overflowVal = hasOverflow ? nameOf(draft.overflowRef) : "未启用（跳过）";

        const schedMode = scheduleDraft.mode || "MANUAL";
        let schedState = "skip";
        let schedTag = "默认";
        let schedTagClass = "is-skip";
        let schedVal = "仅手动";
        if (schedMode === "DAILY") {
            const ok = Boolean(String(scheduleDraft.time || "").trim());
            schedState = ok ? "active" : "missing";
            schedTag = ok ? "定时" : "待填";
            schedTagClass = ok ? "is-req" : "is-miss";
            schedVal = ok ? `每天 ${scheduleDraft.time}` : "未设时间";
        } else if (schedMode === "INTERVAL") {
            const mins = Number(scheduleDraft.intervalMinutes);
            const ok = Number.isSafeInteger(mins) && mins >= 1 && mins <= 2147483647;
            schedState = ok ? "active" : "missing";
            schedTag = ok ? "定时" : "待填";
            schedTagClass = ok ? "is-req" : "is-miss";
            schedVal = ok ? intervalLabel(mins) : "未设间隔";
        }

        const yieldMode = yieldSelect?.value || "STAGE";
        const cleanupRef = draft.cleanupRef || "";
        const cleanupCustom = yieldMode !== "STAGE" || Boolean(cleanupRef);
        const cleanupVal = (yieldMode === "NEVER" ? "不可中断" : "阶段中断")
            + (cleanupRef ? ` · ${nameOf(cleanupRef)}` : " · 沿用溢出点");

        flow.render([
            {
                key: "targets", idx: "01", name: "补货目标", row: 1,
                state: targetMissing ? "missing" : "active",
                tag: targetMissing ? "待填" : "必选",
                tagClass: targetMissing ? "is-miss" : "is-req",
                val: targetVal
            },
            {
                key: "sources", idx: "02", name: "原料来源", row: 1,
                state: sourceMissing ? "missing" : "active",
                tag: sourceMissing ? "待填" : "必选",
                tagClass: sourceMissing ? "is-miss" : "is-req",
                val: sourceVal
            },
            {
                key: "work", idx: "03", name: "工作工位", row: 1,
                state: workMissing ? "missing" : "active",
                tag: workMissing ? "待填" : "必选",
                tagClass: workMissing ? "is-miss" : "is-req",
                val: workVal
            },
            {
                key: "strategy", idx: "04", name: "策略与上限", row: 1,
                state: strategyMissing ? "missing" : "active",
                tag: strategyMissing ? "待填" : (draft.continuous ? "连续" : "生效"),
                tagClass: strategyMissing ? "is-miss" : "is-req",
                val: strategyVal
            },
            {
                key: "emptyBox", idx: "05", name: "打包空盒", row: 2,
                state: emptyMissing ? "missing" : "active",
                tag: emptyMissing ? "待填" : "必选",
                tagClass: emptyMissing ? "is-miss" : "is-req",
                val: emptyVal
            },
            {
                key: "overflow", idx: "06", name: "超产溢出", row: 2,
                optional: true, dashedIncoming: !hasOverflow,
                state: hasOverflow ? "active" : "skip",
                tag: hasOverflow ? "生效" : "跳过",
                tagClass: hasOverflow ? "is-req" : "is-skip",
                val: overflowVal,
                canReset: hasOverflow, resetLabel: "恢复跳过"
            },
            {
                key: "schedule", idx: "07", name: "定时触发", row: 2,
                optional: true, dashedIncoming: schedMode === "MANUAL",
                state: schedState,
                tag: schedTag,
                tagClass: schedTagClass,
                val: schedVal,
                canReset: schedMode !== "MANUAL", resetLabel: "恢复仅手动"
            },
            {
                key: "cleanup", idx: "08", name: "中断收尾", row: 2,
                optional: true, dashedIncoming: !cleanupCustom,
                state: cleanupCustom ? "active" : "skip",
                tag: cleanupCustom ? "已改" : "默认",
                tagClass: cleanupCustom ? "is-req" : "is-skip",
                val: cleanupVal,
                canReset: cleanupCustom, resetLabel: "恢复默认"
            }
        ]);
    }

    /** @param {object} cardData @returns {HTMLElement} */
    function buildDetailPanelElement(cardData) {
        const panel = S.element("div", "craft-restock-result-panel");
        const overview = S.element("div", "craft-restock-detail-section");
        overview.append(
            S.element("h4", "craft-restock-detail-heading", "本轮概况"),
            S.element("p", "craft-restock-overview-text", cardData.headline)
        );
        if (cardData.metaTags.length) {
            const tags = S.element("div", "craft-restock-result-chips");
            for (const tag of cardData.metaTags) {
                tags.append(S.element("span", "craft-restock-result-chip", tag));
            }
            overview.append(tags);
        }
        panel.append(overview);

        if (cardData.restockedRows.length) {
            const section = S.element("div", "craft-restock-detail-section");
            section.append(S.element("h4", "craft-restock-detail-heading",
                `已补物品 · ${cardData.restockedRows.length} 种`));
            const itemsList = S.element("ul", "craft-restock-item-list");
            for (const item of cardData.restockedRows) {
                const li = S.element("li", "craft-restock-item-row");
                li.append(
                    S.element("span", "craft-restock-item-name", item.name),
                    S.element("span", "craft-restock-item-count", item.countText)
                );
                itemsList.append(li);
            }
            section.append(itemsList);
            panel.append(section);
        }

        if (cardData.routedSections.length) {
            const section = S.element("div", "craft-restock-detail-section");
            section.append(S.element("h4", "craft-restock-detail-heading", "超产与副产物"));
            const routedList = S.element("div", "craft-restock-routed-list");
            for (const routed of cardData.routedSections) {
                const block = S.element("div", "craft-restock-routed-block");
                block.append(S.element("span", "craft-restock-routed-label", routed.label));
                for (const entry of routed.entries) {
                    block.append(S.element("span", "craft-restock-routed-entry",
                        `${entry.stage}：${entry.text}`));
                }
                routedList.append(block);
            }
            section.append(routedList);
            panel.append(section);
        }

        if (cardData.skipGroups.length) {
            const section = S.element("div", "craft-restock-detail-section");
            section.append(S.element("h4", "craft-restock-detail-heading",
                `跳过目标 · 共 ${cardData.totalSkipped} 项`));
            const groupsWrap = S.element("div", "craft-restock-skip-groups");
            for (const group of cardData.skipGroups) {
                groupsWrap.append(renderSkipGroupNode(group));
            }
            section.append(groupsWrap);
            panel.append(section);
        }
        return panel;
    }

    /** @returns {void} */
    function renderEditorResultDrawer() {
        if (!detailToggle || !resultDrawer) return;
        const task = current?.task || null;
        const cardData = task
            ? formatResultCard(task, latestRunFor(task.id), categoryZoneNames, catalogItemNames)
            : null;
        if (!cardData || !cardData.hasDetails) {
            resultDrawerOpen = false;
            resultDrawerSignature = "";
            detailToggle.hidden = true;
            detailToggle.setAttribute("aria-expanded", "false");
            resultDrawer.hidden = true;
            resultDrawer.replaceChildren();
            return;
        }
        detailToggle.hidden = false;
        detailToggle.setAttribute("aria-expanded", String(resultDrawerOpen));
        detailToggle.textContent = resultDrawerOpen ? "收起上轮补货明细 ▴" : "查看上轮补货明细 ▾";
        resultDrawer.hidden = !resultDrawerOpen;
        if (!resultDrawerOpen) return;
        const sig = JSON.stringify({taskId: task.id, cardData});
        if (resultDrawerSignature === sig && resultDrawer.children.length) return;
        resultDrawerSignature = sig;
        resultDrawer.replaceChildren();

        const head = S.element("div", "craft-restock-result-drawer-head");
        const titleWrap = S.element("div", "craft-restock-result-drawer-title");
        titleWrap.append(S.element("strong", "", "上轮补货明细"));
        for (const badge of cardData.badges) {
            const chip = S.element("span", "craft-restock-result-badge", badge.label);
            chip.dataset.tone = badge.tone;
            titleWrap.append(chip);
        }
        const closeBtn = S.element("button", "ghost compact", "收起明细");
        closeBtn.type = "button";
        closeBtn.addEventListener("click", () => {
            resultDrawerOpen = false;
            renderEditorResultDrawer();
        });
        head.append(titleWrap, closeBtn);
        resultDrawer.append(head);
        resultDrawer.append(buildDetailPanelElement(cardData));
    }

    window.StowlingCraftRestockDetails = {
        hasDetails(taskId) {
            const task = tasks.find((item) => item.id === taskId);
            if (!task) return false;
            const cardData = formatResultCard(task, latestRunFor(task.id), categoryZoneNames, catalogItemNames);
            return Boolean(cardData?.hasDetails);
        },
        render(taskId, container) {
            if (!container) return false;
            const task = tasks.find((item) => item.id === taskId);
            const cardData = task
                ? formatResultCard(task, latestRunFor(task.id), categoryZoneNames, catalogItemNames)
                : null;
            if (!cardData || !cardData.hasDetails) {
                container.replaceChildren();
                return false;
            }
            container.replaceChildren(buildDetailPanelElement(cardData));
            return true;
        }
    };

    /** @returns {void} */
    function renderSummaries() {
        renderFlow();
        renderEditorResultDrawer();
    }

    /** @returns {object} */
    function readDraftFromForm() {
        return {
            targetRefs: [...selection],
            sources: draftSources.map((s) => ({kind: s.kind, ref: s.ref})),
            workMode: workModeSelect.value === "STATIONS" ? "STATIONS" : "AREA",
            workAreaRef: workAreaSelect.value,
            craftingTableRef: craftingTableSelect.value,
            stonecutterRef: stonecutterSelect.value,
            craftingStandRef: craftingStandSelect.value,
            stonecutterStandRef: stonecutterStandSelect.value,
            boxPlacementAreaRef: boxPlacementSelect.value,
            maxBoxes: Number(maxBoxesInput.value),
            totalBoxes: Number(totalBoxesInput.value),
            refreshMinutes: Number(refreshInput.value),
            staged: strategy.value === "STAGED",
            boxStages: stageInputs.map(input => Number(input.value)),
            continuous: continuousInput.checked,
            emptyBoxSourceRef: emptyBoxSelect.value,
            overflowRef: overflowSelect.value,
            cleanupRef: cleanupDestination.value
        };
    }

    const SKIP_PREVIEW_LIMIT = 50;

    /** @param {object} group @returns {HTMLElement} */
    function renderSkipGroupNode(group) {
        const details = S.element("details", "craft-restock-skip-group");
        details.dataset.tone = group.tone;
        const summary = S.element("summary", "craft-restock-skip-summary");
        const title = S.element("span", "craft-restock-skip-title", group.label);
        const count = S.element("span", "craft-restock-skip-count", `${group.count} 项`);
        const arrow = S.element("span", "craft-restock-skip-chevron");
        arrow.setAttribute("aria-hidden", "true");
        arrow.append(chevronIcon("m6 9 6 6 6-6"));
        const right = S.element("span", "craft-restock-skip-meta");
        right.append(count, arrow);
        summary.append(title, right);
        const listEl = S.element("ul", "craft-restock-skip-list");
        const appendItems = (slice) => {
            for (const item of slice) {
                const li = S.element("li", "craft-restock-skip-item");
                const nameText = item.zoneName
                    ? `${item.zoneName} · ${item.itemName}` : item.itemName;
                li.append(
                    S.element("span", "craft-restock-skip-name", nameText),
                    S.element("span", "craft-restock-skip-reason", item.reason)
                );
                listEl.append(li);
            }
        };
        appendItems(group.items.slice(0, SKIP_PREVIEW_LIMIT));
        details.append(summary, listEl);
        if (group.items.length > SKIP_PREVIEW_LIMIT) {
            const moreBtn = S.element(
                "button",
                "ghost compact craft-restock-skip-more",
                `显示其余 ${group.items.length - SKIP_PREVIEW_LIMIT} 项`
            );
            moreBtn.type = "button";
            moreBtn.addEventListener("click", () => {
                appendItems(group.items.slice(SKIP_PREVIEW_LIMIT));
                moreBtn.remove();
            });
            details.append(moreBtn);
        }
        return details;
    }

    /** @param {object} cardRow @param {object} task */
    function renderResultBlock(cardRow, task) {
        const cardData = formatResultCard(task, latestRunFor(task.id), categoryZoneNames, catalogItemNames);
        if (!cardData) {
            const wasVisible = !cardRow.result.hidden;
            cardRow.resultSignature = "";
            cardRow.result.hidden = true;
            cardRow.result.replaceChildren();
            if (wasVisible) {
                document.dispatchEvent(new CustomEvent("stowling:craft-restock-results-updated"));
            }
            return;
        }
        const open = cardData.hasDetails && expandedResults.has(task.id);
        const signature = JSON.stringify({cardData, open});
        if (cardRow.resultSignature === signature && !cardRow.result.hidden) {
            return;
        }
        cardRow.resultSignature = signature;
        cardRow.result.hidden = false;
        cardRow.result.dataset.tone = cardData.tone;
        cardRow.result.replaceChildren();

        const bar = S.element("div", "craft-restock-result-bar");
        const lead = S.element("div", "craft-restock-result-lead");
        if (cardData.tone === "active") {
            const dot = S.element("span", "craft-restock-live-dot");
            dot.setAttribute("aria-hidden", "true");
            lead.append(dot);
        }
        lead.append(S.element("span", "craft-restock-result-summary", cardData.compactHeadline));
        for (const badge of cardData.badges) {
            const pill = S.element("span", "craft-restock-result-badge", badge.label);
            pill.dataset.tone = badge.tone;
            lead.append(pill);
        }
        bar.append(lead);

        if (cardData.hasDetails) {
            const panelId = `craft-restock-detail-${task.id}`;
            const toggleBtn = S.element(
                "button",
                "ghost compact craft-restock-detail-toggle",
                open ? "收起明细" : "查看明细"
            );
            toggleBtn.type = "button";
            toggleBtn.setAttribute("aria-expanded", String(open));
            toggleBtn.setAttribute("aria-controls", panelId);
            toggleBtn.append(chevronIcon("m6 9 6 6 6-6"));
            toggleBtn.addEventListener("click", () => {
                if (expandedResults.has(task.id)) expandedResults.delete(task.id);
                else expandedResults.add(task.id);
                cardRow.resultSignature = "";
                const latestTask = tasks.find((item) => item.id === task.id) || task;
                renderResultBlock(cardRow, latestTask);
            });
            bar.append(toggleBtn);
            cardRow.result.append(bar);

            if (open) {
                const panel = S.element("div", "craft-restock-result-panel");
                panel.id = panelId;

                const overview = S.element("div", "craft-restock-detail-section");
                overview.append(
                    S.element("h4", "craft-restock-detail-heading", "本轮概况"),
                    S.element("p", "craft-restock-overview-text", cardData.headline)
                );
                if (cardData.metaTags.length) {
                    const tags = S.element("div", "craft-restock-result-chips");
                    for (const tag of cardData.metaTags) {
                        tags.append(S.element("span", "craft-restock-result-chip", tag));
                    }
                    overview.append(tags);
                }
                panel.append(overview);

                if (cardData.restockedRows.length) {
                    const section = S.element("div", "craft-restock-detail-section");
                    section.append(S.element(
                        "h4",
                        "craft-restock-detail-heading",
                        `已补物品 · ${cardData.restockedRows.length} 种`
                    ));
                    const itemsList = S.element("ul", "craft-restock-item-list");
                    for (const item of cardData.restockedRows) {
                        const li = S.element("li", "craft-restock-item-row");
                        li.append(
                            S.element("span", "craft-restock-item-name", item.name),
                            S.element("span", "craft-restock-item-count", item.countText)
                        );
                        itemsList.append(li);
                    }
                    section.append(itemsList);
                    panel.append(section);
                }

                if (cardData.routedSections.length) {
                    const section = S.element("div", "craft-restock-detail-section");
                    section.append(S.element("h4", "craft-restock-detail-heading", "超产与副产物"));
                    const routedList = S.element("div", "craft-restock-routed-list");
                    for (const routed of cardData.routedSections) {
                        const block = S.element("div", "craft-restock-routed-block");
                        block.append(S.element("span", "craft-restock-routed-label", routed.label));
                        for (const entry of routed.entries) {
                            block.append(S.element(
                                "span",
                                "craft-restock-routed-entry",
                                `${entry.stage}：${entry.text}`
                            ));
                        }
                        routedList.append(block);
                    }
                    section.append(routedList);
                    panel.append(section);
                }

                if (cardData.skipGroups.length) {
                    const section = S.element("div", "craft-restock-detail-section");
                    section.append(S.element(
                        "h4",
                        "craft-restock-detail-heading",
                        `跳过目标 · 共 ${cardData.totalSkipped} 项`
                    ));
                    const groupsWrap = S.element("div", "craft-restock-skip-groups");
                    for (const group of cardData.skipGroups) {
                        groupsWrap.append(renderSkipGroupNode(group));
                    }
                    section.append(groupsWrap);
                    panel.append(section);
                }

                cardRow.result.append(panel);
            }
        } else {
            cardRow.result.append(bar);
        }
        document.dispatchEvent(new CustomEvent("stowling:craft-restock-results-updated"));
    }

    /** @returns {void} */
    function controls() {
        for (const option of targetsSelect.options) {
            option.dataset.selectionOrder = String(selection.indexOf(option.value));
        }
        targetsSelect.dataset.selectionNoun = selection.some(ref => ref.startsWith("folder:")) ? "选项" : "分类区";
        const names = selection.map((v) => categoryZoneNames.get(v) || "已失效分类区：" + v);
        targetOrderNote.textContent = names.length > 1
            ? "补货顺序：" + names.join(" → ") : "";
        targetOrderNote.hidden = names.length < 2;

        const isArea = workModeSelect.value !== "STATIONS";
        const staged = strategy.value === "STAGED";
        void Settings.reveal(id("craft-restock-stages"), staged);
        for (const input of stageInputs) input.disabled = !staged;
        void Settings.reveal(workAreaField, isArea);
        void Settings.reveal(stationsField, !isArea);
        workAreaSelect.disabled = !isArea;
        craftingTableSelect.disabled = isArea;
        stonecutterSelect.disabled = isArea;
        craftingStandSelect.disabled = isArea || !craftingTableSelect.value;
        stonecutterStandSelect.disabled = isArea || !stonecutterSelect.value;

        void Settings.reveal(id("craft-restock-daily-field"), mode.value === "DAILY");
        void Settings.reveal(id("craft-restock-interval-field"), mode.value === "INTERVAL");
        time.disabled = mode.value !== "DAILY";
        unit.disabled = interval.disabled = mode.value !== "INTERVAL";

        const disabled = !ready || busy || !S.isConnected();
        const editAllowed = canEdit();
        const runAllowed = canRun();
        const admin = isAdmin();
        const selectedTaskId = current?.task?.id;
        const selectedRunning = Boolean(selectedTaskId)
            && (enabledSchedules.has(selectedTaskId) || runStates.has(selectedTaskId));
        const editingRunning = !admin && selectedRunning;

        add.hidden = !editAllowed;
        add.disabled = disabled || !editAllowed;
        fieldset.disabled = disabled || !editAllowed;
        addSourceButton.disabled = fieldset.disabled;
        for (const el of sourcesContainer.querySelectorAll(
            ".craft-restock-source-row select, .craft-restock-source-remove")) {
            if (el.classList.contains("craft-restock-source-remove")) {
                el.disabled = fieldset.disabled || draftSources.length <= 1;
            } else {
                el.disabled = fieldset.disabled;
            }
        }
        remove.hidden = !selectedTaskId || !editAllowed;
        remove.disabled = disabled || !editAllowed || editingRunning;
        renderSummaries();
        selects?.refresh(true);

        const isDraft = current?.task === null;
        draftCard.hidden = !isDraft;
        draftToggle.disabled = disabled;
        page.disclose(draftToggle, draftBody, isDraft && current.expanded, "自动合成补货",
            isDraft ? (current.localDraftId || "") : "");

        for (const [taskId, row] of savedCards) {
            const selected = current?.task?.id === taskId;
            const dirty = selected && current.dirty;
            const scheduled = Boolean(schedules[taskId]);
            const state = taskSwitch(scheduled, enabledSchedules.has(taskId), runStates.get(taskId));
            const savedTask = tasks.find((task) => task.id === taskId);
            const pending = pendingSwitch?.id === taskId;
            const stopBlocked = state.checked && !admin;
            const needsSource = !state.checked && (row.needsSource || row.needsEmptyBox);
            row.button.disabled = disabled;
            row.toggle.checked = pending ? pendingSwitch.enabled : state.checked;
            row.toggle.disabled = disabled || pending || dirty || needsSource
                || (state.stopping && !state.checked)
                || (!state.checked && !runAllowed) || stopBlocked;
            row.toggle.setAttribute("aria-busy", String(pending));
            row.toggle.title = stopBlocked ? "仅管理员可停止正在运行的任务"
                : !state.checked && !runAllowed ? "当前账号仅有查看权限"
                : needsSource ? row.sourceNotice.textContent
                : dirty ? "修改保存后可切换任务"
                : state.checked ? "停止任务" : "启动任务";
            row.status.textContent = dirty ? "未保存修改" : state.label;
            if (savedTask) renderResultBlock(row, savedTask);
            page.disclose(row.button, row.body, selected && current.expanded, "自动合成补货");
        }
    }

    /** @returns {void} */
    function syncCount() {
        document.dispatchEvent(new CustomEvent("stowling:craft-restock-task-count", {
            detail: {count: tasks.filter(isRestockTask).length, draftActive: current?.task === null}
        }));
    }

    /** @returns {void} */
    function renderNextTimes() {
        for (const [taskId, {nextLabel: label}] of savedCards) {
            const schedule = schedules[taskId];
            const next = nextTimes.get(taskId);
            const zone = schedule?.zoneId || browserZone;
            if (schedule && enabledSchedules.has(taskId) && next) {
                const formatted = new Intl.DateTimeFormat("zh-CN", {timeZone: zone,
                    month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit"})
                    .format(new Date(next));
                label.textContent = "下次触发 " + formatted;
                label.title = zone;
                label.hidden = false;
            } else {
                label.textContent = "";
                label.title = "";
                label.hidden = true;
            }
        }
    }

    /** @param {string} path @returns {SVGElement} */
    function chevronIcon(path) {
        const ns = "http://www.w3.org/2000/svg";
        const svg = document.createElementNS(ns, "svg");
        for (const [k, v] of Object.entries({width: "18", height: "18", viewBox: "0 0 24 24",
            fill: "none", stroke: "currentColor", "stroke-width": "1.8",
            "stroke-linecap": "round", "stroke-linejoin": "round", "aria-hidden": "true"})) {
            svg.setAttribute(k, v);
        }
        const shape = document.createElementNS(ns, "path");
        shape.setAttribute("d", path);
        svg.append(shape);
        return svg;
    }

    /** @returns {SVGElement} */
    function restockTaskIcon() {
        const ns = "http://www.w3.org/2000/svg";
        const svg = document.createElementNS(ns, "svg");
        for (const [k, v] of Object.entries({width: "32", height: "32", viewBox: "0 0 32 32",
            fill: "none", stroke: "currentColor", "stroke-width": "1.65",
            "stroke-linecap": "round", "stroke-linejoin": "round", "aria-hidden": "true"})) {
            svg.setAttribute(k, v);
        }
        const top = document.createElementNS(ns, "rect");
        for (const [k, v] of Object.entries({x: "4", y: "5", width: "24", height: "9",
            rx: "2.2", fill: "var(--tile-top)"})) top.setAttribute(k, v);
        const body = document.createElementNS(ns, "rect");
        for (const [k, v] of Object.entries({x: "5", y: "14", width: "22", height: "13",
            rx: "2.2", fill: "var(--tile-left)"})) body.setAttribute(k, v);
        const grid = document.createElementNS(ns, "path");
        grid.setAttribute("d", "M12 5v9M20 5v9M11 20.5h10M16 17.5v6");
        svg.append(top, body, grid);
        return svg;
    }

    /** @returns {void} */
    function renderRows() {
        const restockTasks = tasks.filter(isRestockTask);
        const keep = new Set(restockTasks.map((task) => task.id));
        for (const [taskId, row] of [...savedCards.entries()]) {
            if (keep.has(taskId)) continue;
            if (formHost === row.body) {
                draftBody.append(form);
                formHost = draftBody;
            }
            savedCards.delete(taskId);
        }
        const ordered = [];
        let targetHost = draftBody;
        for (const task of restockTasks) {
            let row = savedCards.get(task.id);
            if (!row) {
                const card = S.element("article", "pickup-task-module craft-restock-task-module");
                card.dataset.taskId = task.id;
                const header = S.element("div", "pickup-task-header");
                const title = S.element("h3", "pickup-task-title");
                const titleText = S.element("span", "", task.name);
                title.append(restockTaskIcon(), titleText);
                const edit = S.element("button", "pickup-task-expand");
                edit.type = "button";
                edit.append(chevronIcon("m6 9 6 6 6-6"));
                const body = S.element("div", "pickup-task-body");
                body.id = "craft-restock-body-" + task.id;
                void Settings.reveal(body, current?.task?.id === task.id && current.expanded);
                edit.setAttribute("aria-controls", body.id);
                const nextLabel = S.element("p", "refresh-task-timing field-message");
                const result = S.element("div", "move-task-result craft-restock-result");
                result.setAttribute("role", "status");
                result.setAttribute("aria-live", "polite");
                result.hidden = true;
                const status = S.element("span", "visually-hidden");
                status.id = "craft-restock-status-" + task.id;
                status.setAttribute("role", "status");
                status.setAttribute("aria-live", "polite");
                edit.addEventListener("click", () => {
                    open(tasks.find((item) => item.id === task.id));
                });
                const toggle = Settings.switchControl(document.createElement("input"),
                    "运行任务：" + task.name);
                toggle.setAttribute("aria-describedby", status.id);
                toggle.addEventListener("change", () => void setRunning(task.id, toggle.checked));
                header.append(title, edit, toggle);
                body.append(nextLabel);
                const sourceNotice = S.element("p", "refresh-task-timing field-message");
                card.append(header, sourceNotice, result, body, status);
                row = {card, titleText, button: edit, body, toggle, status, nextLabel, result, sourceNotice};
                savedCards.set(task.id, row);
            } else {
                row.titleText.textContent = task.name;
                row.toggle.setAttribute("aria-label", "运行任务：" + task.name);
            }
            const params = task.steps[0].parameters;
            row.needsSource = !parseSources(params?.sources).length;
            row.needsEmptyBox = !String(params?.emptyBoxSourceRef || "").trim();
            row.sourceNotice.textContent = [row.needsSource && RESELECT_SOURCE, row.needsEmptyBox && SELECT_EMPTY_BOX_SOURCE]
                .filter(Boolean).join("。");
            row.sourceNotice.hidden = !row.needsSource && !row.needsEmptyBox;
            if (current?.task?.id === task.id) {
                targetHost = row.body;
            }
            ordered.push(row.card);
        }
        if (formHost !== targetHost) {
            targetHost.append(form);
            formHost = targetHost;
        }
        const sameOrder = list.children.length === ordered.length
            && ordered.every((card, index) => list.children[index] === card);
        if (!sameOrder) {
            list.replaceChildren(...ordered);
        }
        controls();
        renderNextTimes();
        syncCount();
    }

    /** @param {object|null} task @param {object|null} [localDraft] @returns {void} */
    function fillForm(task, localDraft = null) {
        const draft = localDraft?.data?.draft
            ? {...defaultDraft(), ...localDraft.data.draft}
            : (task ? settings(task.steps?.[0]?.parameters) : defaultDraft());
        if (!localDraft) {
            draft.cleanupRef = task?.cleanupPolicy?.destinationRef || "";
        }
        id("craft-restock-yield").value = localDraft?.data?.yieldMode || task?.cleanupPolicy?.yieldMode || "STAGE";
        const schedule = localDraft?.data?.scheduleDraft || (task && schedules[task.id]);
        current.zone = schedule?.zoneId || browserZone;
        selection = [...(draft.targetRefs || [])];
        draftSources = Array.isArray(draft.sources) ? draft.sources.map((s) => ({...s})) : [];
        renderTargetOptions();
        renderLocationSelects(draft);
        workModeSelect.value = draft.workMode;
        totalBoxesInput.value = String(draft.totalBoxes);
        refreshInput.value = String(draft.refreshMinutes ?? 30);
        maxBoxesInput.value = String(draft.maxBoxes);
        strategy.value = draft.staged ? "STAGED" : "ORDERED";
        renderStages(draft.boxStages);
        continuousInput.checked = draft.continuous;
        renderSourcesEditor();

        mode.value = schedule?.mode || "MANUAL";
        time.value = schedule?.time || "04:00";
        const minutes = schedule?.intervalMinutes || (Number(schedule?.interval || 30) * Number(schedule?.unit || 1)) || 30;
        unit.value = schedule?.unit ? String(schedule.unit) : (minutes % 60 === 0 ? "60" : "1");
        interval.value = schedule?.interval ? String(schedule.interval) : String(minutes / Number(unit.value));
        id("craft-restock-zone").textContent = current.zone;
        remove.hidden = !task;
        page.showMessage(task ? "" : "填写目标、原料来源、工作区和打包空盒来源后自动保存");
    }

    /** @param {object|null} [task] @param {object|null} [localDraft] @returns {void} */
    function open(task = null, localDraft = null) {
        const row = task ? savedCards.get(task.id) : {button: draftToggle, body: draftBody};
        if (busy || saving || switching || !ready || !S.isConnected() || !row) return;
        if (!localDraft && current && current.task?.id === task?.id) {
            current.expanded = !current.expanded;
        } else {
            if (!page.switchDraft(current?.dirty,
                Boolean(current?.localDraftId && window.StowlingTaskDrafts?.get(current.localDraftId)))) return;
            current = {
                task,
                revision,
                expanded: true,
                dirty: Boolean(localDraft),
                localDraftId: task ? "" : (localDraft?.id || window.StowlingTaskDrafts?.newId("craft-restock") || ""),
                zone: browserZone,
                schedule: task ? schedules[task.id] : undefined
            };
            row.body.append(form);
            formHost = row.body;
            resultDrawerOpen = false;
            resultDrawerSignature = "";
            fillForm(task, localDraft);
            const initialStep = task
                ? (row.needsSource ? "sources" : row.needsEmptyBox ? "emptyBox" : "targets")
                : "targets";
            flow?.resetView(initialStep);
        }
        if (current.expanded) page.claim();
        controls();
        syncCount();
        row.button.focus();
    }

    /** @returns {void} */
    function close() {
        autosave.cancel();
        current = null;
        draftBody.append(form);
        formHost = draftBody;
        controls();
        syncCount();
    }

    /** @param {object} response @param {boolean} [refill] @returns {void} */
    function apply(response, refill = true) {
        revision = response.revision;
        tasks = response.tasks || [];
        schedules = response.schedules || {};
        enabledSchedules = new Set(response.enabledSchedules || []);
        if (current) {
            const taskId = current.task?.id;
            const saved = taskId && tasks.find((task) => task.id === taskId && isRestockTask(task));
            if (taskId && !saved) {
                close();
            } else if (!current.dirty) {
                current.revision = revision;
                if (saved) {
                    current.task = saved;
                    current.schedule = schedules[taskId];
                    if (refill) fillForm(saved);
                }
            }
        }
        renderRows();
    }

    /** @returns {Promise<void>} */
    async function loadCatalogFallback() {
        if (catalogLoaded) return;
        catalogLoaded = true;
        try {
            const entries = await S.request("/v1/material-catalog");
            if (!Array.isArray(entries)) return;
            const next = new Map();
            for (const entry of entries) {
                if (entry?.id && entry?.name) {
                    next.set(String(entry.id), String(entry.name));
                }
            }
            if (next.size) {
                catalogItemNames = next;
                for (const row of savedCards.values()) row.resultSignature = "";
                controls();
            }
        } catch {
            // Optional fallback for older saved results; ignore when endpoint is unavailable.
        }
    }

    /** @returns {Promise<void>} */
    async function loadResources() {
        void loadCatalogFallback();
        const [response, resources] = await Promise.all([
            S.request(endpoint),
            window.StowlingResourcePicker.load()
        ]);
        resourcesData = {
            coordinates: resources.coordinates || [],
            regions: resources.regions || [],
            warehouses: resources.warehouses || [],
            categoryZones: resources.categoryZones || [],
            catalog: resources.catalog || {}
        };
        categoryZoneNames = new Map();
        resourceNames = new Map();
        const picker = window.StowlingResourcePicker;
        for (const {value, label} of picker.folderOptions?.(resourcesData, ["category-zone"]) || []) {
            categoryZoneNames.set(value, label);
        }
        for (const folder of resourcesData.catalog.folders || []) {
            resourceNames.set("folder:" + folder.id, "文件夹 · " + folder.name);
        }
        for (const coord of resourcesData.coordinates) {
            resourceNames.set("coordinate:" + coord.id, coord.name);
        }
        for (const region of resourcesData.regions) {
            resourceNames.set("region:" + region.id, region.name);
        }
        for (const warehouse of resourcesData.warehouses) {
            resourceNames.set("warehouse:" + warehouse.id, warehouse.name);
        }
        for (const zone of resourcesData.categoryZones) {
            categoryZoneNames.set("category-zone:" + zone.id, zone.name);
            categoryZoneNames.set(zone.id, zone.name);
            resourceNames.set("category-zone:" + zone.id, zone.name);
        }
        if (current) {
            const draft = readDraftFromForm();
            renderTargetOptions();
            renderLocationSelects(draft);
            renderSourcesEditor();
        }
        ready = true;
        apply(response);
    }

    /** @returns {Promise<void>} */
    async function load() {
        if (!canView()) {
            tasks = [];
            ready = true;
            list.hidden = true;
            draftCard.hidden = true;
            add.hidden = true;
            renderRows();
            controls();
            return;
        }
        list.hidden = false;
        if (busy || loading || saving || switching || !S.isConnected()) return;
        loading = true;
        if (!ready) {
            busy = true;
            controls();
        }
        try {
            await loadResources();
        } catch (error) {
            S.handleError(error, "读取自动合成补货任务失败");
        } finally {
            loading = false;
            busy = false;
            controls();
        }
    }

    /** @param {object|null} [detail] */
    function changed(detail = null) {
        document.dispatchEvent(detail
            ? new CustomEvent("stowling:craft-restock-tasks-changed", {detail})
            : new Event("stowling:craft-restock-tasks-changed"));
        document.dispatchEvent(detail
            ? new CustomEvent("stowling:tasks-changed", {detail})
            : new Event("stowling:tasks-changed"));
    }

    /** @returns {Promise<void>} */
    async function save() {
        if (!current?.dirty || busy || loading || saving || switching || !S.isConnected()) return;
        const version = editVersion;
        const previousRevision = revision;
        const draft = readDraftFromForm();
        const scheduleDraft = readScheduleDraft();
        try {
            const taskId = current.task?.id;
            const stepParameters = parameters(draft);
            const error = scheduleError();
            if (error) throw new Error(error);
            const payload = {
                cleanupPolicy: {...current.task?.cleanupPolicy,
                    destinationRef: draft.cleanupRef || null,
                    yieldMode: id("craft-restock-yield").value},
                schedule: schedulePayload(scheduleDraft),
                steps: [{
                    ...(taskId ? {id: current.task.steps[0].id} : {}),
                    kind: "ACTION",
                    moduleId,
                    parameters: stepParameters
                }]
            };
            if (taskId) {
                payload.revision = current.revision;
                for (const key of ["name", "priority", "repeatWhenIdle", "interruptionMode",
                        "interruptionTaskRef", "defaultInterruptionFlow",
                        "requeueAfterInterruption", "folderId"]) {
                    payload[key] = current.task[key];
                }
            }
            saving = true;
            page.showMessage("正在自动保存…");
            const response = taskId
                ? await Autosave.write(`${endpoint}/${taskId}`, "PUT", payload,
                    () => Autosave.latestRevision(endpoint,
                        {task: current.task, schedule: current.schedule},
                        (latest) => ({
                            task: latest.tasks.find((task) => task.id === taskId),
                            schedule: latest.schedules[taskId]
                        })))
                : await Autosave.write(endpoint, "POST", payload);
            const savedId = response.taskId || taskId;
            if (current.localDraftId) {
                window.StowlingTaskDrafts?.remove(current.localDraftId);
                current.localDraftId = "";
            }
            current.task = response.tasks.find((task) => task.id === savedId);
            if (editVersion === version) {
                current.dirty = false;
            }
            remove.hidden = false;
            apply(response, false);
            changed(taskId ? {
                source: "craft-restock",
                action: "update",
                previousRevision,
                revision: response.revision
            } : null);
            page.showMessage(current.dirty ? "未保存修改" : "已自动保存");
        } catch (error) {
            const badStep = invalidStep(draft, scheduleDraft);
            if (badStep) flow?.setStep(badStep);
            page.showMessage(error.message, true);
        } finally {
            saving = false;
            controls();
        }
    }

    /** @param {string} taskId @param {boolean} enabled */
    async function setRunning(taskId, enabled) {
        if (busy || saving || switching || !S.isConnected()) {
            controls();
            return;
        }
        pendingSwitch = {id: taskId, enabled};
        switching = true;
        controls();
        try {
            const action = enabled ? "start" : "stop";
            const path = `/v1/tasks/${encodeURIComponent(taskId)}/${action}`;
            let previousRevision = revision;
            const request = () => S.request(path, {
                method: "POST",
                headers: {"Content-Type": "application/json"},
                body: JSON.stringify({revision: previousRevision})
            });
            const response = await request().catch(async (error) => {
                if (enabled || error.status !== 409 || error.code !== "revision_conflict") {
                    throw error;
                }
                await loadResources();
                previousRevision = revision;
                return savedCards.has(taskId) ? request() : null;
            });
            if (!response) return;
            if (current?.revision === previousRevision) current.revision = response.revision;
            revision = response.revision;
            if (response.scheduleEnabled) enabledSchedules.add(taskId);
            else enabledSchedules.delete(taskId);
            if (response.runState) runStates.set(taskId, response.runState);
            else runStates.delete(taskId);
            if (response.nextAt) nextTimes.set(taskId, response.nextAt);
            else nextTimes.delete(taskId);
            renderNextTimes();
            document.dispatchEvent(new CustomEvent("stowling:task-switch-changed", {
                detail: {previousRevision, revision}
            }));
            S.showToast(enabled
                ? response.scheduleEnabled ? "已开启定时自动合成补货" : "自动合成补货任务已入队"
                : response.runState === "INTERRUPTING" ? "正在安全收尾并停止补货" : "自动合成补货已暂停");
        } catch (error) {
            if (enabled) page.startFailed(savedCards.get(taskId)?.toggle, error);
            S.handleError(error, "切换自动合成补货任务失败");
        } finally {
            switching = false;
            pendingSwitch = null;
            controls();
            savedCards.get(taskId)?.toggle.focus({preventScroll: true});
        }
    }

    /** @returns {Promise<void>} */
    async function deleteTask() {
        const task = current?.task;
        if (!task || busy || saving || switching
                || !window.confirm("删除自动合成补货任务「" + task.name + "」？")) return;
        busy = true;
        controls();
        try {
            const response = await S.request("/v1/tasks/" + task.id, {
                method: "DELETE",
                headers: {"Content-Type": "application/json"},
                body: JSON.stringify({revision: current.revision})
            });
            close();
            apply(response);
            changed();
            S.showToast("自动合成补货任务已删除");
        } catch (error) {
            S.handleError(error, "删除自动合成补货任务失败");
        } finally {
            busy = false;
            controls();
        }
    }

    page.bindEntry(add, () => current?.task === null, () => open());
    draftToggle.addEventListener("click", () => open());
    detailToggle?.addEventListener("click", () => {
        resultDrawerOpen = !resultDrawerOpen;
        renderEditorResultDrawer();
    });
    remove.addEventListener("click", () => void deleteTask());
    addStage.addEventListener("click", () => {
        const values = stageInputs.map(input => input.value);
        renderStages([...values, Number(values.at(-1)) + 1]);
        markDirty();
        stageInputs.at(-1).focus();
        stageInputs.at(-1).select();
    });
    addSourceButton.addEventListener("click", () => {
        draftSources.push({kind: "CHEST", ref: ""});
        renderSourcesEditor();
        markDirty();
    });
    targetsSelect.addEventListener("input", () => {
        selection = selectionOrder(selection,
            Array.from(targetsSelect.selectedOptions, (option) => option.value));
    });
    craftingTableSelect.addEventListener("change", () => {
        if (!craftingTableSelect.value) craftingStandSelect.value = "";
    });
    stonecutterSelect.addEventListener("change", () => {
        if (!stonecutterSelect.value) stonecutterStandSelect.value = "";
    });
    form.addEventListener("input", (event) => {
        if (event.target?.closest?.("#craft-restock-sources-list")) return;
        markDirty();
    });
    id("refresh-move-tasks").addEventListener("click", () => void load());
    document.addEventListener("stowling:tasks-changed", (event) => {
        const detail = event?.detail;
        if (detail?.source === "craft-restock") return;
        if (detail?.action === "update") {
            if (revision === detail.previousRevision) revision = detail.revision;
            if (current?.revision === detail.previousRevision) current.revision = detail.revision;
            return;
        }
        void load();
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:task-switch-changed", ({detail}) => {
        if (revision === detail.previousRevision) revision = detail.revision;
        if (current?.revision === detail.previousRevision) current.revision = detail.revision;
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:refresh-task-status", (event) => {
        nextTimes = new Map(event.detail.triggers
            .filter((trigger) => trigger.type === "SCHEDULED")
            .map((trigger) => [trigger.targetTaskId, trigger.nextAt]));
        runStates = new Map(event.detail.pending.map((run) => [run.taskId, run.state]));
        renderNextTimes();
        controls();
    }, window.Stowling?.pageEvents);
    let lastTerminalRunKey = "";
    document.addEventListener("stowling:task-runs-updated", ({detail}) => {
        recentRuns = Array.isArray(detail?.runs) ? detail.runs : [];
        const terminalKey = tasks.filter(isRestockTask).map((task) => {
            const run = latestRunFor(task.id);
            return run && !["RUNNING", "WAITING", "QUEUED", "INTERRUPTING"].includes(run.state)
                ? `${task.id}:${run.runId}:${run.state}` : "";
        }).filter(Boolean).join("|");
        if (terminalKey && terminalKey !== lastTerminalRunKey) {
            lastTerminalRunKey = terminalKey;
            void load();
            return;
        }
        controls();
    }, window.Stowling?.pageEvents);
    window.StowlingTaskDrafts?.register("craft-restock", {
        open(saved, options = {}) {
            open(null, saved);
            if (!current || current.localDraftId !== saved.id) return;
            const draft = readDraftFromForm();
            const scheduleDraft = readScheduleDraft();
            const badStep = invalidStep(draft, scheduleDraft);
            if (badStep && options.locateMissing) flow?.setStep(badStep);
            try {
                parameters(draft);
                const err = scheduleError();
                if (err) throw new Error(err);
                page.changed();
            } catch (error) {
                page.showMessage(String(error?.message || error), Boolean(options.locateMissing));
            }
        },
        discard(draftId) {
            if (current?.localDraftId === draftId) close();
        }
    });
    S.onConnected(load);
})();
