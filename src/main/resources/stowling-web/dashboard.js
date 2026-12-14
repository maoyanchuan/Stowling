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
        queueCount: document.querySelector("#queue-count"),
        queueDetail: document.querySelector("#queue-detail"),
        overviewAnomalyCount: document.querySelector("#overview-anomaly-count"),
        overviewAnomalyDetail: document.querySelector("#overview-anomaly-detail"),
        triggerStatus: document.querySelector("#dashboard-trigger-status"),
        triggerCount: document.querySelector("#trigger-count"),
        anomalies: document.querySelector("#dashboard-anomalies"),
        anomalyCount: document.querySelector("#anomaly-count"),
        clearAllAnomalies: document.querySelector("#clear-all-anomalies"),
        recent: document.querySelector("#recent-tasks"),
        recentCount: document.querySelector("#recent-count"),
        errors: document.querySelector("#dashboard-errors")
    };
    let feedRevision = 0;
    let refreshBusy = false;
    let latestStatus = null;
    let latestRunsPayload = null;
    let latestAnomalies = [];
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
        ["IDLE", "空闲"],
        ["RUNNING", "已入队"],
        ["COOLDOWN", "冷却中"],
        ["ERROR", "异常"]
    ]);

    /**
     * @param {unknown} state
     * @returns {string}
     */
    function stateLabel(state) {
        const raw = String(state || "").trim();
        if (!raw) {
            return "未知";
        }
        return stateLabels.get(raw.toUpperCase()) || raw;
    }

    /**
     * @param {unknown} state
     * @returns {string}
     */
    function triggerStateLabel(state) {
        const raw = String(state || "").trim();
        if (!raw) {
            return "未知";
        }
        return triggerStateLabels.get(raw.toUpperCase()) || raw;
    }

    /**
     * @param {unknown} state
     * @returns {string}
     */
    function stateTone(state) {
        const raw = String(state || "").toUpperCase();
        if (["RUNNING", "SUCCEEDED"].includes(raw)) {
            return "success";
        }
        if (["WAITING", "INTERRUPTING", "COOLDOWN"].includes(raw)) {
            return "warning";
        }
        if (["ERROR", "FAILED", "INTERRUPTION_FAILED", "CONFIG_INVALID"].includes(raw)) {
            return "danger";
        }
        return "neutral";
    }

    /**
     * @param {unknown} state
     * @returns {string}
     */
    function stateTagClass(state) {
        return `state-tag state-tag--${stateTone(state)}`;
    }

    /**
     * @param {string} message
     * @returns {HTMLLIElement}
     */
    function emptyListState(message) {
        const item = Stowling.element("li", "empty-state empty-state--row", message);
        return item;
    }

    /**
     * @param {unknown} value
     * @returns {HTMLTimeElement}
     */
    function timeElement(value) {
        const time = document.createElement("time");
        time.className = "activity-time";
        if (value) {
            time.dateTime = String(value);
        }
        time.textContent = Stowling.formatDate(value);
        return time;
    }

    /**
     * @param {object|null} runsPayload
     * @returns {{activeRun: object|null, queuedRuns: Array<object>, suspendedRuns: Array<object>}}
     */
    function extractExecutionSnapshot(runsPayload) {
        if (Number.isInteger(runsPayload?.queuedCount)) {
            return {
                activeRun: runsPayload.active || null,
                queuedRuns: runsPayload.queuedCount ? [{taskName: runsPayload.nextTask}] : [],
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
            if (!item || typeof item !== "object") {
                continue;
            }
            const state = String(item.state || "").toUpperCase();
            if (state === "QUEUED") {
                queuedRuns.push(item);
            } else {
                suspendedRuns.push(item);
                const runId = String(item.runId || "").trim();
                if (runId) {
                    suspendedIds.add(runId);
                }
            }
        }
        const activeRun = runs.find((item) => {
            if (!item || typeof item !== "object") {
                return false;
            }
            const state = String(item.state || "").toUpperCase();
            if (!ACTIVE_RUN_STATES.has(state)) {
                return false;
            }
            const runId = String(item.runId || "").trim();
            return !runId || !suspendedIds.has(runId);
        }) || null;
        return { activeRun, queuedRuns, suspendedRuns };
    }

    /**
     * @param {object} run
     * @returns {string}
     */
    function formatActiveTaskDetail(run) {
        const parts = [];
        const totalSteps = Number(run?.totalSteps);
        const completedSteps = Number(run?.completedSteps);
        if (Number.isFinite(totalSteps) && totalSteps > 0) {
            const done = Number.isFinite(completedSteps) ? Math.max(0, completedSteps) : 0;
            parts.push(`步骤 ${done} / ${totalSteps}`);
        }
        const message = String(run?.message || "").trim();
        if (message) {
            parts.push(message);
        }
        return parts.join(" · ") || "正在执行中";
    }

    /**
     * @param {string} statusState
     * @param {{activeRun: object|null, queuedRuns: Array<object>, suspendedRuns: Array<object>}} snapshot
     * @param {Array<object>} anomalies
     * @returns {void}
     */
    function renderSummary(statusState, snapshot, anomalies) {
        if (!elements.summary) {
            return;
        }
        if (statusState === "CONFIG_INVALID") {
            elements.summary.textContent = "配置存在异常，自动化已暂停。";
            return;
        }
        const { activeRun, queuedRuns, suspendedRuns } = snapshot;
        const queuedCount = snapshot.queuedCount ?? queuedRuns.length;
        const anomalyCount = anomalies.length;
        let execPart = "当前空闲";
        if (activeRun) {
            const name = String(activeRun.taskName || "未命名任务");
            const activeState = String(activeRun.state || "").toUpperCase();
            if (activeState === "INTERRUPTION_FAILED") {
                execPart = `「${name}」中断收尾失败`;
            } else if (activeState === "INTERRUPTING") {
                execPart = `正在中断「${name}」`;
            } else if (activeState === "WAITING") {
                execPart = `「${name}」等待中`;
            } else {
                execPart = `正在执行「${name}」`;
            }
        } else if (suspendedRuns.length > 0) {
            const name = String(suspendedRuns[0].taskName || "未命名任务");
            execPart = `「${name}」暂挂待恢复`;
        }
        if (queuedCount === 0 && anomalyCount === 0) {
            elements.summary.textContent = activeRun || suspendedRuns.length > 0
                ? `${execPart}，当前无排队任务与待处理异常。`
                : "当前空闲，没有排队任务与待处理异常。";
            return;
        }
        const parts = [execPart];
        if (queuedCount > 0) {
            const prefix = activeRun || suspendedRuns.length > 0 ? "另有 " : "";
            parts.push(`${prefix}${queuedCount} 个任务排队中`);
        }
        if (anomalyCount > 0) {
            parts.push(`有 ${anomalyCount} 条异常待处理`);
        }
        elements.summary.textContent = `${parts.join("，")}。`;
    }

    /**
     * @returns {void}
     */
    function renderOverview() {
        const statusState = String(latestStatus?.state || "IDLE").toUpperCase();
        const snapshot = extractExecutionSnapshot(latestRunsPayload);
        const anomalies = Array.isArray(latestAnomalies) ? latestAnomalies : [];
        if (elements.state) {
            elements.state.textContent = stateLabel(statusState);
            elements.state.dataset.tone = stateTone(statusState);
        }
        renderSummary(statusState, snapshot, anomalies);

        const { activeRun, queuedRuns, suspendedRuns } = snapshot;
        if (elements.activeTaskName && elements.activeTaskDetail) {
            if (statusState === "CONFIG_INVALID") {
                elements.activeTaskName.textContent = "配置存在异常";
                elements.activeTaskName.dataset.empty = "false";
                elements.activeTaskName.dataset.tone = "danger";
                if (elements.activeTaskState) {
                    elements.activeTaskState.hidden = true;
                    elements.activeTaskState.textContent = "";
                }
                elements.activeTaskDetail.textContent = "自动化已暂停，请先修正配置";
            } else if (activeRun) {
                const runStateText = stateLabel(activeRun.state);
                const sameAsTopState = runStateText === stateLabel(statusState);
                elements.activeTaskName.textContent = String(activeRun.taskName || "未命名任务");
                elements.activeTaskName.dataset.empty = "false";
                elements.activeTaskName.dataset.tone = "";
                if (elements.activeTaskState) {
                    elements.activeTaskState.hidden = sameAsTopState;
                    elements.activeTaskState.className = stateTagClass(activeRun.state);
                    elements.activeTaskState.textContent = sameAsTopState ? "" : runStateText;
                }
                elements.activeTaskDetail.textContent = formatActiveTaskDetail(activeRun);
            } else if (suspendedRuns.length > 0) {
                const suspended = suspendedRuns[0];
                elements.activeTaskName.textContent = String(suspended.taskName || "未命名任务");
                elements.activeTaskName.dataset.empty = "false";
                elements.activeTaskName.dataset.tone = "";
                if (elements.activeTaskState) {
                    elements.activeTaskState.hidden = false;
                    elements.activeTaskState.className = "state-tag state-tag--warning";
                    elements.activeTaskState.textContent = "暂挂待恢复";
                }
                elements.activeTaskDetail.textContent = formatActiveTaskDetail(suspended);
            } else {
                elements.activeTaskName.textContent = "暂无运行中任务";
                elements.activeTaskName.dataset.empty = "true";
                elements.activeTaskName.dataset.tone = "";
                if (elements.activeTaskState) {
                    elements.activeTaskState.hidden = true;
                    elements.activeTaskState.textContent = "";
                }
                elements.activeTaskDetail.textContent = "执行器空闲，当前没有运行中的任务";
            }
        }

        if (elements.queueCount && elements.queueDetail) {
            const queuedCount = snapshot.queuedCount ?? queuedRuns.length;
            elements.queueCount.textContent = `${queuedCount} 个`;
            elements.queueCount.dataset.tone = queuedCount > 0 || suspendedRuns.length > 0
                ? "active"
                : "neutral";
            const queueDetails = [];
            if (suspendedRuns.length > 0 && activeRun) {
                queueDetails.push(`暂挂待恢复：${String(suspendedRuns[0].taskName || "任务")}`);
            }
            if (queuedCount === 1) {
                queueDetails.push(`下一项：${String(queuedRuns[0].taskName || "任务")}`);
            } else if (queuedCount > 1) {
                queueDetails.push(`下一项：${String(queuedRuns[0].taskName || "任务")} 等 ${queuedCount} 项`);
            }
            elements.queueDetail.textContent = queueDetails.join(" · ") || "当前没有排队中的任务";
        }

        if (elements.overviewAnomalyCount && elements.overviewAnomalyDetail) {
            const anomalyCount = anomalies.length;
            const hasDanger = anomalies.some(
                (item) => String(item?.severity || "").toUpperCase() === "DANGER"
            );
            elements.overviewAnomalyCount.textContent = `${anomalyCount} 条`;
            elements.overviewAnomalyCount.dataset.tone = anomalyCount === 0
                ? "neutral"
                : hasDanger
                    ? "danger"
                    : "warning";
            if (anomalyCount === 0) {
                elements.overviewAnomalyDetail.textContent = "运行正常，当前无异常记录";
            } else {
                const latest = anomalies[0];
                const taskName = String(latest?.taskName || "任务");
                const reason = String(latest?.reason || "未知异常");
                elements.overviewAnomalyDetail.textContent = anomalyCount > 1
                    ? `最新：${taskName} · ${reason}`
                    : `${taskName} · ${reason}`;
            }
        }
    }

    /**
     * @param {boolean} [background]
     * @param {Set<string> | null} [domains]
     * @returns {Promise<void>}
     */
    async function refresh(background = false, domains = null, initialStatus = null) {
        if (refreshBusy) {
            return;
        }
        const loadRuntime = !domains || domains.has("runtime");
        const loadAnomalies = !domains || domains.has("anomalies");
        if (!loadRuntime && !loadAnomalies) {
            return;
        }
        refreshBusy = true;
        if (!background) {
            elements.overview?.setAttribute("aria-busy", "true");
            elements.errors.replaceChildren();
        }
        try {
            const revision = feedRevision;
            const [status, runs, anomalies] = await Promise.all([
                loadRuntime ? initialStatus || Stowling.request("/v1/status") : Promise.resolve(null),
                loadRuntime ? Stowling.request("/v1/task-runs", {view: "dashboard"}) : Promise.resolve(null),
                loadAnomalies ? Stowling.request("/v1/task-anomalies") : Promise.resolve(null)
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
                renderTriggerStatuses(
                    Array.isArray(runs?.triggers) ? runs.triggers : []
                );
                renderRuns(Array.isArray(runs?.runs) ? runs.runs : []);
            }
            Stowling.previews.set("dashboard", {runs: latestRunsPayload, anomalies: latestAnomalies});
            elements.errors.replaceChildren();
        } catch (error) {
            const message = error instanceof Error ? error.message : "未知错误";
            const staleMessage = `同步失败，正在显示上次数据。${message}`;
            if (elements.errors.textContent !== staleMessage) {
                elements.errors.textContent = staleMessage;
            }
            const unauthorized =
                error instanceof Stowling.ApiError && error.status === 401;
            if (!background || unauthorized) {
                Stowling.handleError(error, "刷新状态失败");
            }
        } finally {
            refreshBusy = false;
            if (!background) {
                elements.overview?.setAttribute("aria-busy", "false");
            }
        }
    }

    /**
     * @param {Array<object>} items
     * @returns {void}
     */
    function renderAnomalies(items) {
        if (!elements.anomalies || !elements.anomalyCount) {
            return;
        }
        const canClear = Stowling.isAdmin();
        elements.anomalies.replaceChildren();
        elements.anomalyCount.textContent = String(items.length);
        if (elements.clearAllAnomalies) {
            elements.clearAllAnomalies.hidden = !canClear || items.length === 0;
            elements.clearAllAnomalies.disabled = !canClear || items.length === 0;
        }
        if (items.length === 0) {
            elements.anomalies.append(emptyListState("当前没有任务异常记录。"));
            return;
        }
        for (const item of items) {
            const row = Stowling.element("li", "dashboard-row anomaly-row");
            row.dataset.anomalyId = String(item.id || "");
            const heading = Stowling.element("div", "activity-heading");
            heading.append(
                Stowling.element("strong", "", String(item.taskName || "任务")),
                Stowling.element(
                    "span",
                    item.severity === "DANGER" ? "state-tag state-tag--danger" : "state-tag state-tag--warning",
                    String(item.location || "任务执行")
                )
            );
            if (item.occurrences > 1) {
                heading.append(Stowling.element("span", "state-tag state-tag--neutral", `×${item.occurrences}`));
            }
            const reason = Stowling.element(
                "p",
                "activity-message",
                String(item.reason || "未知异常")
            );
            const meta = Stowling.element("div", "anomaly-actions");
            meta.append(timeElement(item.occurredAt));
            if (canClear) {
                const clearButton = Stowling.element(
                    "button",
                    "text-link dashboard-clear-button",
                    "清除"
                );
                clearButton.type = "button";
                clearButton.setAttribute(
                    "aria-label",
                    `清除异常：${String(item.taskName || "任务")}`
                );
                clearButton.addEventListener("click", () => void clearAnomaly(String(item.id || "")));
                meta.append(clearButton);
            }
            row.append(heading, reason, meta);
            elements.anomalies.append(row);
        }
    }

    /**
     * @param {string} id
     * @returns {Promise<void>}
     */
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

    /** @returns {Promise<void>} */
    async function clearAllAnomalies() {
        try {
            const response = await Stowling.request("/v1/task-anomalies", {
                method: "DELETE"
            });
            feedRevision++;
            latestAnomalies = Array.isArray(response?.items) ? response.items : [];
            renderAnomalies(latestAnomalies);
            renderOverview();
        } catch (error) {
            Stowling.handleError(error, "清除全部异常记录失败");
        }
    }

    /**
     * @param {Array<object>} triggers
     * @returns {void}
     */
    function renderTriggerStatuses(triggers) {
        elements.triggerStatus.replaceChildren();
        elements.triggerCount.textContent = String(triggers.length);
        if (triggers.length === 0) {
            elements.triggerStatus.append(emptyListState(
                "当前没有开启中的监听或定时任务，可在任务管理中开启。"
            ));
            return;
        }
        for (const trigger of triggers) {
            const row = Stowling.element("li", "dashboard-row trigger-row");
            const heading = Stowling.element("div", "dashboard-row-heading");
            heading.append(
                Stowling.element("strong", "", String(trigger.triggerName || "触发器")),
                Stowling.element(
                    "span",
                    stateTagClass(trigger.state),
                    triggerStateLabel(trigger.state)
                )
            );
            const target = String(trigger.targetTaskName || "目标任务");
            const message = String(trigger.message || "暂无补充信息");
            row.append(
                heading,
                Stowling.element(
                    "p",
                    "dashboard-row-detail",
                    `${target} · ${message}`
                )
            );
            elements.triggerStatus.append(row);
        }
    }

    /**
     * @param {Array<object>} runs
     * @returns {void}
     */
    function renderRuns(runs) {
        elements.recent.replaceChildren();
        const visible = runs.filter((run) => run.state !== "QUEUED");
        if (visible.length === 0) {
            elements.recentCount.textContent = "0";
            elements.recent.append(emptyListState(
                "当前没有运行记录。启动任务后，最近状态会显示在这里。"
            ));
            return;
        }
        const displayed = visible.slice(0, 8);
        elements.recentCount.textContent = String(displayed.length);
        for (const run of displayed) {
            const row = Stowling.element("li", "dashboard-row activity-row");
            const heading = Stowling.element("div", "activity-heading");
            heading.append(
                Stowling.element("strong", "", String(run.taskName || "任务")),
                Stowling.element(
                    "span",
                    stateTagClass(run.state),
                    stateLabel(run.state)
                )
            );
            row.append(
                heading,
                Stowling.element(
                    "p",
                    "activity-message",
                    String(run.message || "没有补充说明")
                ),
                timeElement(run.updatedAt)
            );
            elements.recent.append(row);
        }
    }

    elements.clearAllAnomalies?.addEventListener("click", () => void clearAllAnomalies());
    Stowling.onConnected(status => {
        const preview = Stowling.previews.get("dashboard");
        if (preview) {
            latestStatus = status;
            latestRunsPayload = preview.runs;
            latestAnomalies = preview.anomalies;
            renderOverview();
            renderRuns(preview.runs.runs || []);
            renderTriggerStatuses(preview.runs.triggers || []);
            renderAnomalies(preview.anomalies);
            elements.errors.textContent = "正在更新，暂时显示上次记录…";
        }
        return refresh(!!preview, null, status);
    });
    if (typeof Stowling.watchSync === "function") {
        Stowling.watchSync({
            domains: ["runtime", "anomalies"],
            busyIntervalMs: 1500,
            idleIntervalMs: 6000,
            onChange: (changed) => refresh(true, changed),
            onError: (error) => {
                const message = error instanceof Error ? error.message : "未知错误";
                const staleMessage = `同步失败，正在显示上次数据。${message}`;
                if (elements.errors.textContent !== staleMessage) {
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
