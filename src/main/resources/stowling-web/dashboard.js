(() => {
    "use strict";

    const Stowling = window.Stowling;
    const elements = {
        overview: document.querySelector(".dashboard-overview"),
        summary: document.querySelector("#dashboard-summary"),
        state: document.querySelector("#status-state"),
        activeTaskName: document.querySelector("#active-task-name"),
        activeTaskState: document.querySelector("#active-task-state"),
        activeTaskDetail: document.querySelector("#active-task-detail"),
        progressStrip: document.querySelector("#dashboard-progress-strip"),
        progressSegments: document.querySelector("#dashboard-progress-segments"),
        progressValue: document.querySelector("#dashboard-progress-value"),
        anomalyBanner: document.querySelector("#dashboard-anomaly-banner"),
        anomalyBannerTag: document.querySelector("#dashboard-anomaly-banner-tag"),
        anomalyBannerText: document.querySelector("#dashboard-anomaly-banner-text"),
        bannerTasksLink: document.querySelector("#dashboard-banner-tasks-link"),
        openTasksLink: document.querySelector("#dashboard-open-tasks"),
        refreshButton: document.querySelector("#dashboard-refresh-button"),
        triggersLink: document.querySelector("#dash-triggers-link"),
        recentLink: document.querySelector("#dash-recent-link"),
        triggerStatus: document.querySelector("#dashboard-trigger-status"),
        triggerCount: document.querySelector("#trigger-count"),
        anomalies: document.querySelector("#dashboard-anomalies"),
        anomalyCount: document.querySelector("#anomaly-count"),
        clearAllAnomalies: document.querySelector("#clear-all-anomalies"),
        recent: document.querySelector("#recent-tasks"),
        recentCount: document.querySelector("#recent-count"),
        errors: document.querySelector("#dashboard-errors"),
        cardTasks: document.querySelector("#dash-card-tasks"),
        tasksTotal: document.querySelector("#dash-tasks-total"),
        tasksMeta: document.querySelector("#dash-tasks-meta"),
        cardCoords: document.querySelector("#dash-card-coordinates"),
        coordsTotal: document.querySelector("#dash-coords-total"),
        coordsMeta: document.querySelector("#dash-coords-meta"),
        cardStorage: document.querySelector("#dash-card-storage"),
        storageTotal: document.querySelector("#dash-storage-total"),
        storageMeta: document.querySelector("#dash-storage-meta"),
        cardBackpack: document.querySelector("#dash-card-backpack"),
        backpackTotal: document.querySelector("#dash-backpack-total"),
        backpackMeta: document.querySelector("#dash-backpack-meta")
    };

    let feedRevision = 0;
    let refreshBusy = false;
    let latestStatus = null;
    let latestRunsPayload = null;
    let latestAnomalies = [];
    let latestModules = {
        tasks: null,
        coordinates: null,
        storage: null,
        backpack: null
    };

    const ACTIVE_RUN_STATES = new Set([
        "RUNNING",
        "WAITING",
        "INTERRUPTING",
        "INTERRUPTION_FAILED"
    ]);

    const stateLabels = new Map([
        ["IDLE", "空闲"],
        ["RUNNING", "运行中"],
        ["CONFIG_INVALID", "配置异常"],
        ["QUEUED", "排队中"],
        ["WAITING", "等待中"],
        ["INTERRUPTING", "正在中断"],
        ["INTERRUPTION_FAILED", "中断收尾失败"],
        ["SUCCEEDED", "已完成"],
        ["FAILED", "失败"],
        ["SKIPPED", "已跳过"],
        ["PREEMPTED", "已中断"],
        ["CANCELLED", "已取消"],
        ["COOLDOWN", "冷却中"],
        ["ERROR", "异常"]
    ]);

    const triggerStateLabels = new Map([
        ["IDLE", "监听中"],
        ["RUNNING", "已入队"],
        ["COOLDOWN", "冷却中"],
        ["ERROR", "异常"]
    ]);

    /** @param {unknown} state @returns {string} */
    function stateLabel(state) {
        const raw = String(state || "").trim();
        if (!raw) return "未知";
        return stateLabels.get(raw.toUpperCase()) || raw;
    }

    /** @param {unknown} state @returns {string} */
    function triggerStateLabel(state) {
        const raw = String(state || "").trim();
        if (!raw) return "未知";
        return triggerStateLabels.get(raw.toUpperCase()) || raw;
    }

    /** @param {unknown} state @returns {string} */
    function stateTone(state) {
        const raw = String(state || "").toUpperCase();
        if (["RUNNING", "SUCCEEDED"].includes(raw)) return "success";
        if (["WAITING", "INTERRUPTING", "COOLDOWN"].includes(raw)) return "warning";
        if (["ERROR", "FAILED", "INTERRUPTION_FAILED", "CONFIG_INVALID"].includes(raw)) return "danger";
        return "neutral";
    }

    /** @param {unknown} state @returns {string} */
    function stateTagClass(state) {
        return `state-tag state-tag--${stateTone(state)}`;
    }

    /** @param {string} pageId @returns {boolean} */
    function canView(pageId) {
        return typeof Stowling.canViewPage === "function" ? Stowling.canViewPage(pageId) : true;
    }

    /** @param {string} message @param {boolean} [healthy] @returns {HTMLLIElement} */
    function emptyListState(message, healthy = false) {
        return Stowling.element(
            "li",
            healthy ? "dash-empty-row is-healthy" : "dash-empty-row",
            message
        );
    }

    /** @param {unknown} value @returns {HTMLTimeElement} */
    function timeElement(value) {
        const time = document.createElement("time");
        time.className = "activity-time";
        if (value) time.dateTime = String(value);
        time.textContent = Stowling.formatDate(value);
        return time;
    }

    /** @param {number} value @returns {string} */
    function formatNum(value) {
        return Number(value || 0).toLocaleString("zh-CN");
    }

    /** @param {object|null} runsPayload */
    function extractExecutionSnapshot(runsPayload) {
        if (Number.isInteger(runsPayload?.queuedCount)) {
            return {
                activeRun: runsPayload.active || null,
                queuedRuns: runsPayload.queuedCount ? [{ taskName: runsPayload.nextTask }] : [],
                queuedCount: runsPayload.queuedCount,
                suspendedRuns: runsPayload.paused ? [runsPayload.paused] : []
            };
        }
        const runs = Array.isArray(runsPayload?.runs) ? runsPayload.runs : [];
        const queue = Array.isArray(runsPayload?.queue) ? runsPayload.queue : [];
        const queuedRuns = [];
        const suspendedRuns = [];
        const suspendedIds = new Set();
        for (const item of queue) {
            if (!item || typeof item !== "object") continue;
            const state = String(item.state || "").toUpperCase();
            if (state === "QUEUED") {
                queuedRuns.push(item);
            } else {
                suspendedRuns.push(item);
                const runId = String(item.runId || "").trim();
                if (runId) suspendedIds.add(runId);
            }
        }
        const activeRun = runs.find((item) => {
            if (!item || typeof item !== "object") return false;
            const state = String(item.state || "").toUpperCase();
            if (!ACTIVE_RUN_STATES.has(state)) return false;
            const runId = String(item.runId || "").trim();
            return !runId || !suspendedIds.has(runId);
        }) || null;
        return { activeRun, queuedRuns, queuedCount: queuedRuns.length, suspendedRuns };
    }

    /** @param {object} run @returns {string} */
    function formatActiveTaskDetail(run) {
        const parts = [];
        const totalSteps = Number(run?.totalSteps);
        const completedSteps = Number(run?.completedSteps);
        if (Number.isFinite(totalSteps) && totalSteps > 0) {
            const done = Number.isFinite(completedSteps) ? Math.max(0, completedSteps) : 0;
            parts.push(`步骤 ${done} / ${totalSteps}`);
        }
        const message = String(run?.message || "").trim();
        if (message) parts.push(message);
        return parts.join(" · ") || "正在执行中";
    }

    /** @param {string} meterState @param {number} filledCount @param {string} label */
    function renderProgressMeter(meterState, filledCount, label) {
        if (elements.progressSegments) {
            elements.progressSegments.dataset.state = meterState;
            const segments = elements.progressSegments.querySelectorAll("i");
            segments.forEach((seg, idx) => {
                seg.classList.toggle("is-filled", idx < filledCount);
            });
        }
        if (elements.progressValue) {
            elements.progressValue.textContent = label;
        }
    }

    /** @returns {void} */
    function syncPermissionVisibility() {
        const showTasks = canView("tasks");
        const showCoords = canView("coordinates");
        const showStorage = canView("storage");
        const showBackpack = canView("backpack");

        if (elements.openTasksLink) elements.openTasksLink.hidden = !showTasks;
        if (elements.bannerTasksLink) elements.bannerTasksLink.hidden = !showTasks;
        if (elements.triggersLink) elements.triggersLink.hidden = !showTasks;
        if (elements.recentLink) elements.recentLink.hidden = !showTasks;

        if (elements.cardTasks) elements.cardTasks.hidden = !showTasks;
        if (elements.cardCoords) elements.cardCoords.hidden = !showCoords;
        if (elements.cardStorage) elements.cardStorage.hidden = !showStorage;
        if (elements.cardBackpack) elements.cardBackpack.hidden = !showBackpack;
    }

    /** @returns {void} */
    function renderOverview() {
        syncPermissionVisibility();
        const statusState = String(latestStatus?.state || "IDLE").toUpperCase();
        const snapshot = extractExecutionSnapshot(latestRunsPayload);
        const anomalies = Array.isArray(latestAnomalies) ? latestAnomalies : [];
        const { activeRun, queuedRuns, suspendedRuns } = snapshot;
        const queuedCount = snapshot.queuedCount ?? queuedRuns.length;

        if (elements.state) {
            elements.state.textContent = stateLabel(statusState);
            elements.state.dataset.tone = stateTone(statusState);
        }

        if (elements.summary) {
            if (statusState === "CONFIG_INVALID") {
                elements.summary.textContent = "配置存在异常，自动化已暂停，请检查相关配置。";
            } else {
                let execPart = "当前空闲";
                if (activeRun) {
                    const name = String(activeRun.taskName || "未命名任务");
                    const activeState = String(activeRun.state || "").toUpperCase();
                    if (activeState === "INTERRUPTION_FAILED") execPart = `「${name}」中断收尾失败`;
                    else if (activeState === "INTERRUPTING") execPart = `正在中断「${name}」`;
                    else if (activeState === "WAITING") execPart = `「${name}」等待中`;
                    else execPart = `正在执行「${name}」`;
                } else if (suspendedRuns.length > 0) {
                    execPart = `「${String(suspendedRuns[0].taskName || "未命名任务")}」暂挂待恢复`;
                }
                const parts = [execPart];
                if (queuedCount > 0) parts.push(`${queuedCount} 个任务排队中`);
                if (anomalies.length > 0) parts.push(`${anomalies.length} 条异常待处理`);
                if (parts.length === 1) {
                    elements.summary.textContent = activeRun || suspendedRuns.length > 0
                        ? `${execPart}，当前无排队任务与待处理异常。`
                        : "系统运行正常，当前没有排队任务与待处理异常。";
                } else {
                    elements.summary.textContent = `${parts.join("，")}。`;
                }
            }
        }

        if (elements.progressStrip && elements.activeTaskName && elements.activeTaskDetail) {
            elements.progressStrip.classList.remove("is-idle", "is-active", "is-warning", "is-danger");
            if (statusState === "CONFIG_INVALID") {
                elements.progressStrip.classList.add("is-danger");
                elements.activeTaskName.textContent = "配置存在异常";
                elements.activeTaskName.dataset.empty = "false";
                if (elements.activeTaskState) elements.activeTaskState.hidden = true;
                elements.activeTaskDetail.textContent = "自动化已暂停，请先修正配置后再运行";
                renderProgressMeter("failed", 8, "异常");
            } else if (activeRun) {
                const runState = String(activeRun.state || "").toUpperCase();
                const runStateText = stateLabel(runState);
                const sameAsTop = runStateText === stateLabel(statusState);
                const isDanger = runState === "INTERRUPTION_FAILED";
                const isWarn = runState === "WAITING" || runState === "INTERRUPTING";
                elements.progressStrip.classList.add(isDanger ? "is-danger" : isWarn ? "is-warning" : "is-active");
                elements.activeTaskName.textContent = String(activeRun.taskName || "未命名任务");
                elements.activeTaskName.dataset.empty = "false";
                if (elements.activeTaskState) {
                    elements.activeTaskState.hidden = sameAsTop;
                    elements.activeTaskState.className = stateTagClass(runState);
                    elements.activeTaskState.textContent = sameAsTop ? "" : runStateText;
                }
                const extraQueue = queuedCount > 0 ? ` · 另有 ${queuedCount} 项排队` : "";
                elements.activeTaskDetail.textContent = formatActiveTaskDetail(activeRun) + extraQueue;

                const totalSteps = Number(activeRun.totalSteps);
                const completedSteps = Number(activeRun.completedSteps);
                if (isDanger) {
                    renderProgressMeter("failed", 8, "失败");
                } else if (Number.isFinite(totalSteps) && totalSteps > 0) {
                    const ratio = Math.max(0, Math.min(1, (Number(completedSteps) || 0) / totalSteps));
                    const filled = Math.max(1, Math.round(ratio * 8));
                    renderProgressMeter(isWarn ? "warning" : "running", filled, `${Math.round(ratio * 100)}%`);
                } else {
                    renderProgressMeter(isWarn ? "warning" : "flowing", 4, runStateText);
                }
            } else if (suspendedRuns.length > 0) {
                const suspended = suspendedRuns[0];
                elements.progressStrip.classList.add("is-warning");
                elements.activeTaskName.textContent = String(suspended.taskName || "未命名任务");
                elements.activeTaskName.dataset.empty = "false";
                if (elements.activeTaskState) {
                    elements.activeTaskState.hidden = false;
                    elements.activeTaskState.className = "state-tag state-tag--warning";
                    elements.activeTaskState.textContent = "暂挂待恢复";
                }
                elements.activeTaskDetail.textContent = formatActiveTaskDetail(suspended);
                renderProgressMeter("warning", 4, "暂挂");
            } else {
                elements.progressStrip.classList.add("is-idle");
                elements.activeTaskName.textContent = "暂无运行中任务";
                elements.activeTaskName.dataset.empty = "true";
                if (elements.activeTaskState) elements.activeTaskState.hidden = true;
                elements.activeTaskDetail.textContent = queuedCount > 0
                    ? `当前有 ${queuedCount} 个任务排队等待启动`
                    : "执行器空闲，可随时前往任务管理启动或配置任务";
                renderProgressMeter("idle", 0, "空闲");
            }
        }

        if (elements.anomalyBanner && elements.anomalyBannerText && elements.anomalyBannerTag) {
            if (anomalies.length === 0) {
                elements.anomalyBanner.hidden = true;
            } else {
                const hasDanger = anomalies.some(
                    (item) => String(item?.severity || "").toUpperCase() === "DANGER"
                );
                const latest = anomalies[0];
                elements.anomalyBanner.hidden = false;
                elements.anomalyBanner.classList.toggle("is-error", hasDanger);
                elements.anomalyBannerTag.textContent = `${anomalies.length} 条待处理异常`;
                elements.anomalyBannerText.textContent =
                    `${String(latest?.taskName || "任务")} · ${String(latest?.reason || "未知异常")}`;
            }
        }

        renderModuleCards();
    }

    /** @returns {void} */
    function renderModuleCards() {
        const snapshot = extractExecutionSnapshot(latestRunsPayload);
        const triggers = Array.isArray(latestRunsPayload?.triggers) ? latestRunsPayload.triggers : [];
        const anomalies = Array.isArray(latestAnomalies) ? latestAnomalies : [];

        // 1. Tasks card
        if (elements.tasksTotal && elements.tasksMeta) {
            if (latestModules.tasks) {
                elements.tasksTotal.textContent = formatNum(latestModules.tasks.total);
            } else {
                elements.tasksTotal.textContent = "--";
            }
            const chips = [];
            if (snapshot.activeRun) {
                chips.push(makeChip("运行中 1", "active"));
            }
            if ((snapshot.queuedCount ?? snapshot.queuedRuns.length) > 0) {
                chips.push(makeChip(`排队 ${snapshot.queuedCount ?? snapshot.queuedRuns.length}`, "active"));
            }
            if (triggers.length > 0) {
                chips.push(makeChip(`监听 ${triggers.length}`, "neutral"));
            }
            if (anomalies.length > 0) {
                chips.push(makeChip(`异常 ${anomalies.length}`, "warn"));
            }
            if (chips.length === 0) {
                chips.push(makeChip("全部空闲", "neutral"));
            }
            elements.tasksMeta.replaceChildren(...chips);
        }

        // 2. Coordinates card
        if (elements.coordsTotal && elements.coordsMeta) {
            const c = latestModules.coordinates;
            if (!c) {
                elements.coordsTotal.textContent = "--";
                elements.coordsMeta.textContent = "等待同步坐标库";
            } else {
                elements.coordsTotal.textContent = formatNum(c.points + c.regions + c.zones);
                elements.coordsMeta.replaceChildren(
                    makeDotStat("point", `点 ${c.points}`),
                    makeDotStat("region", `区域 ${c.regions}`),
                    makeDotStat("zone", `分类区 ${c.zones}`),
                    makeDotStat("folder", `文件夹 ${c.folders}`)
                );
            }
        }

        // 3. Storage card
        if (elements.storageTotal && elements.storageMeta) {
            const st = latestModules.storage;
            if (!st) {
                elements.storageTotal.textContent = "--";
                elements.storageMeta.textContent = "等待读取仓库记录";
            } else {
                elements.storageTotal.textContent = formatNum(st.count);
                elements.storageMeta.replaceChildren(
                    makeChip(`容器 ${formatNum(st.containerCount)}`, "neutral"),
                    makeChip(`满盒 ${formatNum(st.full)}`, "active"),
                    makeChip(`未满 ${formatNum(st.partial)}`, "neutral"),
                    makeChip(`空盒 ${formatNum(st.empty)}`, "neutral")
                );
            }
        }

        // 4. Backpack card
        if (elements.backpackTotal && elements.backpackMeta) {
            const bp = latestModules.backpack;
            if (!bp) {
                elements.backpackTotal.textContent = "--";
                elements.backpackMeta.textContent = "等待读取背包数据";
            } else if (!bp.available) {
                elements.backpackTotal.textContent = "--";
                elements.backpackMeta.replaceChildren(makeChip("等待游戏数据", "neutral"));
            } else {
                elements.backpackTotal.textContent = `${bp.occupied} / 36`;
                elements.backpackMeta.replaceChildren(
                    makeChip(`空位 ${36 - bp.occupied}`, "neutral"),
                    makeChip(`已锁 ${bp.locked} 组`, bp.locked > 0 ? "active" : "neutral"),
                    makeChip(bp.busy ? "任务运行中" : "可调整锁定", bp.busy ? "warn" : "neutral")
                );
            }
        }
    }

    /** @param {string} text @param {"neutral"|"active"|"warn"} tone */
    function makeChip(text, tone = "neutral") {
        return Stowling.element("span", `dash-mini-chip is-${tone}`, text);
    }

    /** @param {string} type @param {string} text */
    function makeDotStat(type, text) {
        const wrap = Stowling.element("span", "dash-dot-stat");
        const dot = Stowling.element("span", "coord-dot");
        dot.dataset.type = type;
        dot.setAttribute("aria-hidden", "true");
        wrap.append(dot, document.createTextNode(text));
        return wrap;
    }

    /** @param {Set<string> | null} domains */
    async function loadModuleSummaries(domains) {
        const loadAll = !domains;
        const jobs = [];

        if (canView("tasks") && (loadAll || domains.has("runtime"))) {
            jobs.push(
                Promise.allSettled([
                    Stowling.request("/v1/tasks"),
                    Stowling.request("/v1/auto-classify-tasks"),
                    Stowling.request("/v1/auto-eat-tasks")
                ]).then(([reg, cls, eat]) => {
                    let total = 0;
                    let ok = false;
                    if (reg.status === "fulfilled") {
                        total += Array.isArray(reg.value?.tasks) ? reg.value.tasks.length : 0;
                        ok = true;
                    }
                    if (cls.status === "fulfilled") {
                        total += Array.isArray(cls.value?.items) ? cls.value.items.length : 0;
                        ok = true;
                    }
                    if (eat.status === "fulfilled") {
                        total += Array.isArray(eat.value?.items) ? eat.value.items.length : 0;
                        ok = true;
                    }
                    if (ok) latestModules.tasks = { total };
                })
            );
        }

        if (canView("coordinates") && loadAll) {
            jobs.push(
                Stowling.request("/v1/coordinate-resources", { view: "library" })
                    .then((res) => {
                        latestModules.coordinates = {
                            points: Array.isArray(res?.coordinates) ? res.coordinates.length : 0,
                            regions: Array.isArray(res?.regions) ? res.regions.length : 0,
                            zones: Array.isArray(res?.categoryZones) ? res.categoryZones.length : 0,
                            folders: Array.isArray(res?.catalog?.folders) ? res.catalog.folders.length : 0
                        };
                    })
                    .catch(() => {})
            );
        }

        if (canView("storage") && (loadAll || domains.has("warehouse"))) {
            jobs.push(
                Stowling.request("/v1/warehouse-inventory", { view: "inventory:::0:" })
                    .then((res) => {
                        const containers = Array.isArray(res?.containers) ? res.containers : [];
                        latestModules.storage = {
                            count: Number(res?.count ?? (Array.isArray(res?.rows) ? res.rows.length : 0)),
                            containerCount: Number(res?.containerCount ?? containers.length),
                            full: Number(res?.full ?? containers.reduce((s, c) => s + (c.fullBoxes || 0), 0)),
                            partial: Number(res?.partial ?? containers.reduce((s, c) => s + (c.partialBoxes || 0), 0)),
                            empty: Number(res?.empty ?? containers.reduce((s, c) => s + (c.emptyBoxes || 0), 0))
                        };
                    })
                    .catch(() => {})
            );
        }

        if (canView("backpack") && (loadAll || domains.has("backpack") || domains.has("runtime"))) {
            jobs.push(
                Stowling.request("/v1/player-inventory")
                    .then((res) => {
                        const occupied = Array.isArray(res?.slots)
                            ? res.slots.filter((s) => Number(s?.count) > 0).length
                            : 0;
                        latestModules.backpack = {
                            available: res?.available === true,
                            busy: res?.busy === true,
                            occupied,
                            locked: Array.isArray(res?.lockedSlots) ? res.lockedSlots.length : 0
                        };
                    })
                    .catch(() => {})
            );
        }

        if (jobs.length > 0) {
            await Promise.allSettled(jobs);
        }
    }

    /**
     * @param {boolean} [background]
     * @param {Set<string> | null} [domains]
     * @param {object | null} [initialStatus]
     */
    async function refresh(background = false, domains = null, initialStatus = null) {
        if (refreshBusy) return;
        const loadRuntime = !domains || domains.has("runtime");
        const loadAnomalies = !domains || domains.has("anomalies");
        const loadModules = !domains || domains.has("runtime") || domains.has("warehouse") || domains.has("backpack");
        if (!loadRuntime && !loadAnomalies && !loadModules) return;

        refreshBusy = true;
        if (!background) {
            elements.overview?.setAttribute("aria-busy", "true");
            if (elements.refreshButton) elements.refreshButton.disabled = true;
            elements.errors?.replaceChildren();
        }
        try {
            const revision = feedRevision;
            const [status, runs, anomalies] = await Promise.all([
                loadRuntime ? initialStatus || Stowling.request("/v1/status") : Promise.resolve(null),
                loadRuntime ? Stowling.request("/v1/task-runs", { view: "dashboard" }) : Promise.resolve(null),
                loadAnomalies ? Stowling.request("/v1/task-anomalies") : Promise.resolve(null),
                loadModules ? loadModuleSummaries(domains) : Promise.resolve()
            ]);
            if (loadRuntime) {
                latestStatus = status;
                latestRunsPayload = runs;
            }
            if (loadAnomalies && revision === feedRevision) {
                latestAnomalies = Array.isArray(anomalies?.items) ? anomalies.items : [];
                renderAnomalies(latestAnomalies);
            }
            renderOverview();
            if (loadRuntime) {
                renderTriggerStatuses(Array.isArray(runs?.triggers) ? runs.triggers : []);
                renderRuns(Array.isArray(runs?.runs) ? runs.runs : []);
            }
            Stowling.previews.set("dashboard", {
                runs: latestRunsPayload,
                anomalies: latestAnomalies,
                modules: { ...latestModules }
            });
            elements.errors?.replaceChildren();
        } catch (error) {
            const message = error instanceof Error ? error.message : "未知错误";
            const staleMessage = `同步失败，正在显示上次数据。${message}`;
            if (elements.errors && elements.errors.textContent !== staleMessage) {
                elements.errors.textContent = staleMessage;
            }
            const unauthorized = error instanceof Stowling.ApiError && error.status === 401;
            if (!background || unauthorized) {
                Stowling.handleError(error, "刷新状态失败");
            }
        } finally {
            refreshBusy = false;
            if (!background) {
                elements.overview?.setAttribute("aria-busy", "false");
                if (elements.refreshButton) elements.refreshButton.disabled = false;
            }
        }
    }

    /** @param {Array<object>} items */
    function renderAnomalies(items) {
        if (!elements.anomalies || !elements.anomalyCount) return;
        const canClear = Stowling.isAdmin();
        elements.anomalies.replaceChildren();
        elements.anomalyCount.textContent = String(items.length);
        if (elements.clearAllAnomalies) {
            elements.clearAllAnomalies.hidden = !canClear || items.length === 0;
            elements.clearAllAnomalies.disabled = !canClear || items.length === 0;
        }
        if (items.length === 0) {
            elements.anomalies.append(emptyListState("当前运行正常，没有待处理异常。", true));
            return;
        }
        for (const item of items) {
            const isDanger = String(item.severity || "").toUpperCase() === "DANGER";
            const row = Stowling.element(
                "li",
                `dash-anomaly-card${isDanger ? " is-danger" : ""}`
            );
            row.dataset.anomalyId = String(item.id || "");
            const head = Stowling.element("div", "dash-anomaly-head");
            const titleGroup = Stowling.element("div", "activity-heading");
            titleGroup.append(
                Stowling.element("strong", "", String(item.taskName || "任务")),
                Stowling.element(
                    "span",
                    isDanger ? "state-tag state-tag--danger" : "state-tag state-tag--warning",
                    String(item.location || "任务执行")
                )
            );
            if (item.occurrences > 1) {
                titleGroup.append(Stowling.element("span", "state-tag state-tag--neutral", `×${item.occurrences}`));
            }
            const meta = Stowling.element("div", "anomaly-actions");
            meta.append(timeElement(item.occurredAt));
            if (canClear) {
                const clearButton = Stowling.element("button", "text-link dashboard-clear-button", "清除");
                clearButton.type = "button";
                clearButton.setAttribute("aria-label", `清除异常：${String(item.taskName || "任务")}`);
                clearButton.addEventListener("click", () => void clearAnomaly(String(item.id || "")));
                meta.append(clearButton);
            }
            head.append(titleGroup, meta);
            const reason = Stowling.element("p", "activity-message", String(item.reason || "未知异常"));
            row.append(head, reason);
            elements.anomalies.append(row);
        }
    }

    /** @param {string} id */
    async function clearAnomaly(id) {
        if (!id) return;
        try {
            const response = await Stowling.request(
                `/v1/task-anomalies/${encodeURIComponent(id)}`,
                { method: "DELETE" }
            );
            feedRevision++;
            latestAnomalies = Array.isArray(response?.items) ? response.items : [];
            renderAnomalies(latestAnomalies);
            renderOverview();
        } catch (error) {
            Stowling.handleError(error, "清除异常记录失败");
        }
    }

    async function clearAllAnomalies() {
        try {
            const response = await Stowling.request("/v1/task-anomalies", { method: "DELETE" });
            feedRevision++;
            latestAnomalies = Array.isArray(response?.items) ? response.items : [];
            renderAnomalies(latestAnomalies);
            renderOverview();
        } catch (error) {
            Stowling.handleError(error, "清除全部异常记录失败");
        }
    }

    /** @param {Array<object>} triggers */
    function renderTriggerStatuses(triggers) {
        if (!elements.triggerStatus || !elements.triggerCount) return;
        elements.triggerStatus.replaceChildren();
        elements.triggerCount.textContent = String(triggers.length);
        if (triggers.length === 0) {
            elements.triggerStatus.append(emptyListState("暂无开启中的监听或定时任务。"));
            return;
        }
        for (const trigger of triggers) {
            const row = Stowling.element("li", "dash-trigger-item");
            const heading = Stowling.element("div", "dashboard-row-heading");
            heading.append(
                Stowling.element("strong", "", String(trigger.triggerName || "触发器")),
                Stowling.element("span", stateTagClass(trigger.state), triggerStateLabel(trigger.state))
            );
            const target = String(trigger.targetTaskName || "目标任务");
            const message = String(trigger.message || "等待触发条件");
            row.append(
                heading,
                Stowling.element("p", "dashboard-row-detail", `${target} · ${message}`)
            );
            elements.triggerStatus.append(row);
        }
    }

    /** @param {Array<object>} runs */
    function renderRuns(runs) {
        if (!elements.recent || !elements.recentCount) return;
        elements.recent.replaceChildren();
        const visible = runs.filter((run) => run.state !== "QUEUED");
        if (visible.length === 0) {
            elements.recentCount.textContent = "0";
            elements.recent.append(emptyListState("暂无运行记录，启动任务后会按时间记录在这里。"));
            return;
        }
        const displayed = visible.slice(0, 8);
        elements.recentCount.textContent = String(displayed.length);
        for (const run of displayed) {
            const tone = stateTone(run.state);
            const row = Stowling.element("li", "dash-timeline-item");
            row.dataset.tone = tone;
            const card = Stowling.element("div", "dash-timeline-micro");
            const head = Stowling.element("div", "dash-timeline-head");
            const left = Stowling.element("div", "activity-heading");
            left.append(
                Stowling.element("strong", "", String(run.taskName || "任务")),
                Stowling.element("span", stateTagClass(run.state), stateLabel(run.state))
            );
            head.append(left, timeElement(run.updatedAt));
            card.append(
                head,
                Stowling.element("p", "activity-message", String(run.message || "没有补充说明"))
            );
            row.append(card);
            elements.recent.append(row);
        }
    }

    elements.clearAllAnomalies?.addEventListener("click", () => void clearAllAnomalies());
    elements.refreshButton?.addEventListener("click", () => void refresh(false, null, null));

    Stowling.onConnected((status) => {
        const preview = Stowling.previews.get("dashboard");
        if (preview) {
            latestStatus = status;
            latestRunsPayload = preview.runs;
            latestAnomalies = preview.anomalies || [];
            if (preview.modules) latestModules = { ...latestModules, ...preview.modules };
            renderOverview();
            renderRuns(preview.runs?.runs || []);
            renderTriggerStatuses(preview.runs?.triggers || []);
            renderAnomalies(latestAnomalies);
            if (elements.errors) elements.errors.textContent = "正在更新，暂时显示上次记录…";
        }
        return refresh(!!preview, null, status);
    });

    if (typeof Stowling.watchSync === "function") {
        Stowling.watchSync({
            domains: ["runtime", "anomalies", "warehouse", "backpack"],
            busyIntervalMs: 1500,
            idleIntervalMs: 6000,
            onChange: (changed) => refresh(true, changed),
            onError: (error) => {
                const message = error instanceof Error ? error.message : "未知错误";
                const staleMessage = `同步失败，正在显示上次数据。${message}`;
                if (elements.errors && elements.errors.textContent !== staleMessage) {
                    elements.errors.textContent = staleMessage;
                }
            }
        });
    } else {
        window.setInterval(() => {
            if (Stowling.isConnected() && document.visibilityState !== "hidden") {
                void refresh(true);
            }
        }, 5000);
        document.addEventListener("visibilitychange", () => {
            if (document.visibilityState === "visible" && Stowling.isConnected()) {
                void refresh(true);
            }
        }, window.Stowling?.pageEvents);
    }

    Stowling.mountPage("dashboard");
})();
