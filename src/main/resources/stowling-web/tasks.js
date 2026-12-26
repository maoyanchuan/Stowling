(() => {
    "use strict";

    const Stowling = window.Stowling;
    const Model = window.StowlingTaskModel;
    const Monitor = window.StowlingTaskMonitorModel;
    const Move = window.StowlingMoveTaskModel;
    const Coordinates = window.StowlingCoordinateModel;
    const Autosave = window.StowlingTaskAutosave;
    const taskLogs = Monitor.createLogBuffer(200);
    const state = {
        triggerStatuses: [],
        modules: [],
        runs: [],
        activity: null,
        scans: [],
        scanSession: "",
        scanLogRevision: "",
        queue: [],
        runRequestId: 0,
        lastRunResponseId: 0,
        clearingLogs: false,
        monitorTimer: 0,
        moveRevision: "",
        moveDraftRevision: "",
        moveOriginal: null,
        moveTasks: [],
        eatingTaskIds: [],
        autoTaskCount: 0,
        autoEatTaskCount: 0,
        materialTaskCount: 0,
        organizeCount: 0,
        organizeDraft: false,
        refreshTaskCount: 0,
        craftRestockTaskCount: 0,
        refreshDraftActive: false,
        craftRestockDraftActive: false,
        materialDraftActive: false,
        autoDraftActive: false,
        autoEatDraftActive: false,
        coordinates: [],
        moveDraft: Move.newDraft(),
        moveLocalDraftId: "",
        moveFormOpen: false,
        moveDraftActive: false,
        moveResourcesReady: false,
        moveLoading: false,
        moveBusy: false,
        moveSaving: false,
        moveEditVersion: 0,
        moveDirty: false,
        movePendingRuns: new Map(),
        stopArmedRuns: new Set(),
        logFilter: "all"
    };

    const elements = {
        moveForm: document.querySelector("#move-task-form"),
        moveFields: document.querySelector("#move-task-fields"),
        moveDraftCard: document.querySelector("#move-task-draft"),
        moveDraftToggle: document.querySelector("#toggle-move-draft"),
        moveDraftBody: document.querySelector("#move-draft-body"),
        moveCount: document.querySelector("#move-task-count"),
        movePlaceholder: document.querySelector("#move-task-placeholder"),
        moveSourceSaved: document.querySelector("#move-source-saved"),
        moveSourceManual: document.querySelector("#move-source-manual"),
        moveSavedTarget: document.querySelector("#move-saved-target"),
        moveManualTarget: document.querySelector("#move-manual-target"),
        moveManualX: document.querySelector("#move-manual-x"),
        moveManualY: document.querySelector("#move-manual-y"),
        moveManualZ: document.querySelector("#move-manual-z"),
        moveManualNote: document.querySelector("#move-manual-note"),
        moveCoordinate: document.querySelector("#move-saved-coordinate"),
        moveNote: document.querySelector("#move-target-note"),
        moveStagePill: document.querySelector("#move-stage-pill"),
        moveStageState: document.querySelector("#move-stage-state"),
        moveMessage: document.querySelector("#move-task-message"),
        moveResourcesMessage: document.querySelector("#move-resources-message"),
        newMove: document.querySelector("#new-move-task"),
        moveList: document.querySelector("#move-task-list"),
        refreshMove: document.querySelector("#refresh-move-tasks"),
        removeMove: document.querySelector("#delete-move-task"),
        runtime: document.querySelector("#runtime-list"),
        queueList: document.querySelector("#task-queue-list"),
        refreshRuns: document.querySelector("#refresh-runs-button"),
        monitorMessage: document.querySelector("#task-monitor-message"),
        progressLabel: document.querySelector("#task-progress-label"),
        progressValue: document.querySelector("#task-progress-value"),
        progressSegments: document.querySelector("#task-progress-segments"),
        progressDetail: document.querySelector("#task-progress-detail"),
        logList: document.querySelector("#task-log-list"),
        logFilters: document.querySelector("#task-log-filters"),
        logFootCount: document.querySelector("#task-log-foot-count"),
        exportLogs: document.querySelector("#export-task-logs"),
        fullExportLogs: document.querySelector("#export-full-task-logs"),
        clearLogs: document.querySelector("#clear-task-logs"),
        showRunDetails: document.querySelector("#show-run-details"),
        closeRunDetails: document.querySelector("#close-run-details"),
        runDetails: document.querySelector("#task-run-details")
    };

    const moveRows = new Map();
    let moveFormHost = elements.moveDraftBody;
    const moveSelect = window.StowlingTaskSelect?.create(elements.moveForm);
    const moveSave = Autosave.create(elements.moveForm, saveMoveTask,
        () => state.moveBusy || state.moveLoading || state.moveSaving);
    const page = window.StowlingTaskEditor.create({
        source: "move", form: elements.moveForm, message: elements.moveMessage,
        draftToggle: elements.moveDraftToggle, autosave: moveSave, problem,
        expanded: () => state.moveFormOpen,
        collapse() {
            state.moveFormOpen = false;
            syncMoveDisclosure();
        }
    });

    function problem(reason) {
        const text = reason || Move.validateDraft(state.moveDraft, state.coordinates)[0];
        if (!text || !/坐标|移动目标/.test(text)) return null;
        if (state.moveDraft.source === "manual") {
            if (/^Y\b|Y 坐标/.test(text) && elements.moveManualY) return [elements.moveManualY, text];
            if (/^Z\b|Z 坐标/.test(text) && elements.moveManualZ) return [elements.moveManualZ, text];
            if (elements.moveManualX) return [elements.moveManualX, text];
        }
        return [elements.moveCoordinate, text];
    }

    const canManageRuntime = () => (typeof Stowling.canManageRuntime === "function"
        ? Stowling.canManageRuntime() : true);
    const canViewMove = () => (typeof Stowling.canViewTask === "function"
        ? Stowling.canViewTask("move") : true);
    const canRunMove = () => (typeof Stowling.canRunTask === "function"
        ? Stowling.canRunTask("move") : true);
    const canEditMove = () => (typeof Stowling.canEditTask === "function"
        ? Stowling.canEditTask("move") : true);

    function syncTaskSelectionPanelVisibility() {
        const selectionPanel = document.querySelector(".task-selection-panel");
        if (!selectionPanel || typeof Stowling.authEnabled !== "function" || !Stowling.authEnabled()) {
            return;
        }
        const buttons = Array.from(selectionPanel.querySelectorAll(".move-task-option"));
        const anyEditable = buttons.some((button) => !button.hidden);
        selectionPanel.hidden = !anyEditable;
    }

    /**
     * @returns {Promise<void>}
     */
    async function loadMoveResources() {
        if (!canViewMove()) {
            state.moveTasks = [];
            state.moveResourcesReady = true;
            elements.moveList.hidden = true;
            elements.moveDraftCard.hidden = true;
            elements.newMove.hidden = true;
            elements.moveResourcesMessage.hidden = true;
            renderMoveTaskList();
            updateMoveControls();
            return;
        }
        elements.moveList.hidden = false;
        if (state.moveBusy || state.moveLoading || state.moveSaving) {
            return;
        }
        state.moveLoading = true;
        if (!state.moveResourcesReady) {
            updateMoveControls();
            elements.moveResourcesMessage.hidden = false;
            elements.moveResourcesMessage.textContent = "正在读取任务和坐标…";
            elements.moveResourcesMessage.classList.remove("error");
        }
        try {
            const [tasks, coordinates] = await Promise.all([
                Stowling.request("/v1/tasks"),
                window.StowlingResourcePicker?.load() ?? Stowling.request("/v1/coordinates")
            ]);
            state.moveRevision = String(tasks?.revision || "");
            const definitions = Array.isArray(tasks?.tasks)
                ? tasks.tasks.map(Model.normalizeTask) : [];
            state.moveTasks = definitions.filter(Move.isMoveTask);
            state.eatingTaskIds = definitions.filter(task => task.steps.length === 1
                && task.steps[0].moduleId === "AUTO_EAT").map(task => task.id);
            state.coordinates = Coordinates.normalizeCoordinates(coordinates).coordinates;
            state.moveResourcesReady = true;
            if (state.moveDraft.id && !state.moveDirty) {
                const refreshed = state.moveTasks.find(
                    (task) => task.id === state.moveDraft.id
                );
                if (refreshed) {
                    state.moveDraft = Move.draftFromTask(refreshed);
                    state.moveOriginal = refreshed;
                    state.moveDraftRevision = state.moveRevision;
                } else {
                    state.moveDraft = Move.newDraft();
                    state.moveDraftActive = false;
                    state.moveFormOpen = false;
                }
            }
            syncMoveForm();
            renderMoveTaskList();
            elements.moveResourcesMessage.textContent = "";
            elements.moveResourcesMessage.hidden = true;
        } catch (error) {
            state.moveResourcesReady = false;
            elements.moveResourcesMessage.hidden = false;
            elements.moveResourcesMessage.textContent = "读取失败，请点击刷新重试";
            elements.moveResourcesMessage.classList.add("error");
            Stowling.handleError(error, "读取移动任务和坐标失败");
        } finally {
            state.moveLoading = false;
            updateMoveControls();
        }
    }

    /**
     * @returns {void}
     */
    function renderMoveCoordinates() {
        const selectedId = state.moveDraft.coordinateId;
        elements.moveCoordinate.replaceChildren();
        const placeholder = Stowling.element("option", "", state.coordinates.length
            ? "请选择已保存坐标" : "暂无坐标，请先在坐标页面添加");
        placeholder.value = "";
        elements.moveCoordinate.append(placeholder);
        for (const coordinate of state.coordinates) {
            const label = `${coordinate.name} · ${coordinate.x}, ${coordinate.y}, ${coordinate.z}`;
            const option = Stowling.element("option", "", label);
            option.value = coordinate.id;
            elements.moveCoordinate.append(option);
        }
        if (selectedId && !state.coordinates.some((point) => point.id === selectedId)) {
            const missing = Stowling.element("option", "", "原坐标已不存在，请重新选择");
            missing.value = selectedId;
            missing.disabled = true;
            elements.moveCoordinate.append(missing);
        }
        elements.moveCoordinate.value = selectedId;
        window.StowlingResourcePicker?.group(elements.moveCoordinate, "coordinate");
    }

    /**
     * @returns {void}
     */
    function renderMoveTaskList() {
        const keep = new Set(state.moveTasks.map((task) => task.id));
        for (const [id, row] of [...moveRows.entries()]) {
            if (keep.has(id)) continue;
            if (moveFormHost === row.body) {
                elements.moveDraftBody.append(elements.moveForm);
                moveFormHost = elements.moveDraftBody;
            }
            moveRows.delete(id);
        }
        const ordered = [];
        let targetHost = elements.moveDraftBody;
        for (const task of state.moveTasks) {
            let row = moveRows.get(task.id);
            if (!row) {
                const card = Stowling.element("article",
                    "pickup-task-module coordinate-task-module");
                card.dataset.taskId = task.id;
                const button = Stowling.element("button", "pickup-task-expand");
                button.type = "button";
                button.dataset.taskId = task.id;
                const body = Stowling.element("div", "pickup-task-body");
                body.id = `move-task-body-${task.id}`;
                void window.StowlingSettings.reveal(body,
                    state.moveDraft.id === task.id && state.moveFormOpen);
                button.setAttribute("aria-controls", body.id);
                button.append(moveIcon("m6 9 6 6 6-6"));
                button.addEventListener("click", () => {
                    selectMoveTask(state.moveTasks.find((item) => item.id === task.id));
                });
                const title = Stowling.element("h3", "pickup-task-title");
                const titleText = Stowling.element("span", "", task.name);
                title.append(moveTaskIcon(), titleText);
                const status = Stowling.element("span", "visually-hidden");
                status.id = `move-task-status-${task.id}`;
                status.setAttribute("role", "status");
                status.setAttribute("aria-live", "polite");
                const header = Stowling.element("div", "pickup-task-header");
                const run = window.StowlingSettings.switchControl(
                    document.createElement("input"), `开始任务：${task.name}`);
                run.setAttribute("aria-describedby", status.id);
                run.addEventListener("change", () => void queueMoveTask(task.id, run.checked));
                header.append(title, button, run);
                card.append(header, body, status);
                row = { card, titleText, button, body, status, run };
                moveRows.set(task.id, row);
            } else {
                row.titleText.textContent = task.name;
            }
            if (state.moveDraft.id === task.id) {
                targetHost = row.body;
            }
            ordered.push(row.card);
        }
        if (moveFormHost !== targetHost) {
            targetHost.append(elements.moveForm);
            moveFormHost = targetHost;
        }
        const sameOrder = elements.moveList.children.length === ordered.length
            && ordered.every((card, index) => elements.moveList.children[index] === card);
        if (!sameOrder) {
            elements.moveList.replaceChildren(...ordered);
        }
        updateMoveControls();
    }

    /** @returns {SVGElement} */
    function moveTaskIcon() {
        const ns = "http://www.w3.org/2000/svg";
        const icon = document.createElementNS(ns, "svg");
        for (const [key, value] of Object.entries({width: "32", height: "32",
            viewBox: "0 0 32 32", fill: "none", stroke: "currentColor",
            "stroke-width": "1.65", "stroke-linecap": "round", "stroke-linejoin": "round",
            "aria-hidden": "true"})) {
            icon.setAttribute(key, value);
        }
        const pad = document.createElementNS(ns, "path");
        pad.setAttribute("fill", "var(--tile-left)");
        pad.setAttribute("d", "m5 24 11-4.5L27 24l-11 4.5Z");
        const pin = document.createElementNS(ns, "path");
        pin.setAttribute("fill", "var(--tile-top)");
        pin.setAttribute("d",
            "M16 4c-4.4 0-8 3.4-8 7.8 0 4.8 8 11.7 8 11.7s8-6.9 8-11.7C24 7.4 20.4 4 16 4Z");
        const hole = document.createElementNS(ns, "circle");
        hole.setAttribute("cx", "16");
        hole.setAttribute("cy", "11.8");
        hole.setAttribute("r", "2.7");
        hole.setAttribute("fill", "var(--tile-left)");
        icon.append(pad, pin, hole);
        return icon;
    }

    /** @param {string} path @returns {SVGElement} */
    function moveIcon(path) {
        const namespace = "http://www.w3.org/2000/svg";
        const icon = document.createElementNS(namespace, "svg");
        for (const [key, value] of Object.entries({width: "18", height: "18",
            viewBox: "0 0 24 24", fill: "none", stroke: "currentColor",
            "stroke-width": "1.8", "stroke-linecap": "round", "stroke-linejoin": "round",
            "aria-hidden": "true"})) {
            icon.setAttribute(key, value);
        }
        const shape = document.createElementNS(namespace, "path");
        shape.setAttribute("d", path);
        icon.append(shape);
        return icon;
    }

    /**
     * @returns {void}
     */
    function syncMoveDisclosure() {
        const newDraft = state.moveDraftActive && !state.moveDraft.id;
        elements.moveForm.hidden = false;
        moveSelect?.refresh(true);
        elements.moveDraftCard.hidden = !newDraft;
        page.disclose(elements.moveDraftToggle, elements.moveDraftBody,
            newDraft && state.moveFormOpen, "移动到坐标", newDraft ? state.moveLocalDraftId : "");
        const savedCount = state.moveTasks.length + state.autoTaskCount + state.autoEatTaskCount
            + state.materialTaskCount + state.organizeCount + state.refreshTaskCount + state.craftRestockTaskCount;
        const stashedCount = window.StowlingTaskDrafts?.list?.().length || 0;
        elements.movePlaceholder.hidden = !state.moveResourcesReady || savedCount > 0 || newDraft
            || state.autoDraftActive || state.autoEatDraftActive || state.materialDraftActive
            || state.organizeDraft || state.refreshDraftActive || state.craftRestockDraftActive
            || stashedCount > 0;
        elements.moveCount.textContent = String(savedCount);
        for (const [id, row] of moveRows) {
            const selected = state.moveDraft.id === id;
            const expanded = selected && state.moveFormOpen;
            page.disclose(row.button, row.body, expanded, "任务");
        }
    }

    /**
     * @param {object | null} task
     * @returns {void}
     */
    function selectMoveTask(task = null) {
        if (state.moveBusy || state.moveLoading || state.moveSaving || !state.moveResourcesReady
                || !Stowling.isConnected()) {
            return;
        }
        if (task && state.moveDraft.id === task.id) {
            state.moveFormOpen = !state.moveFormOpen;
            if (state.moveFormOpen) page.claim();
            syncMoveDisclosure();
            return;
        }
        if (!page.switchDraft(state.moveDirty, Boolean(state.moveLocalDraftId && window.StowlingTaskDrafts?.get(state.moveLocalDraftId)))) return;
        state.moveOriginal = task;
        state.moveDraftRevision = state.moveRevision;
        state.moveDraft = task
            ? Move.draftFromTask(task) : {...Move.newDraft(), source: "saved"};
        state.moveLocalDraftId = task ? "" : (window.StowlingTaskDrafts?.newId("move") || "");
        state.moveDirty = false;
        state.moveDraftActive = !task;
        state.moveFormOpen = true;
        page.claim();
        page.showMessage(task ? "" : "选择或填写目标后自动保存");
        syncMoveForm();
        renderMoveTaskList();
        if (task) {
            moveRows.get(task.id)?.button.focus();
        } else {
            elements.moveDraftToggle.focus();
        }
    }

    /**
     * @returns {void}
     */
    function toggleMoveDraft() {
        if (state.moveBusy || state.moveLoading || !state.moveResourcesReady
                || !Stowling.isConnected()) {
            return;
        }
        state.moveFormOpen = !state.moveFormOpen;
        if (state.moveFormOpen) page.claim();
        syncMoveDisclosure();
    }

    /**
     * @returns {void}
     */
    function syncMoveForm() {
        const draft = state.moveDraft;
        if (elements.moveManualX && elements.moveManualX.value !== draft.x) {
            elements.moveManualX.value = draft.x;
        }
        if (elements.moveManualY && elements.moveManualY.value !== draft.y) {
            elements.moveManualY.value = draft.y;
        }
        if (elements.moveManualZ && elements.moveManualZ.value !== draft.z) {
            elements.moveManualZ.value = draft.z;
        }
        renderMoveCoordinates();
        updateMoveTarget();
        updateMoveControls();
    }

    /**
     * @returns {void}
     */
    function readMoveForm() {
        state.moveDraft = {
            ...state.moveDraft,
            priority: "NORMAL",
            source: state.moveDraft.source === "manual" ? "manual" : "saved",
            coordinateId: elements.moveCoordinate.value,
            x: elements.moveManualX ? elements.moveManualX.value : state.moveDraft.x,
            y: elements.moveManualY ? elements.moveManualY.value : state.moveDraft.y,
            z: elements.moveManualZ ? elements.moveManualZ.value : state.moveDraft.z
        };
    }

    /**
     * @param {"saved" | "manual"} source
     * @returns {void}
     */
    function setMoveSource(source) {
        const next = source === "manual" ? "manual" : "saved";
        if (state.moveDraft.source === next) return;
        state.moveEditVersion += 1;
        state.moveDraft = { ...state.moveDraft, source: next };
        state.moveDirty = true;
        saveMoveLocalDraft();
        updateMoveTarget();
        updateMoveControls();
        page.changed();
        if (next === "manual") {
            elements.moveManualX?.focus();
        }
    }

    function saveMoveLocalDraft() {
        if (!(state.moveDraftActive && !state.moveDraft.id && state.moveLocalDraftId)) {
            return;
        }
        const err = Move.validateDraft(state.moveDraft, state.coordinates)[0];
        if (err) {
            window.StowlingTaskDrafts?.save({
                id: state.moveLocalDraftId,
                type: "move",
                name: "草稿 · 新建移动到坐标",
                kindLabel: "移动到坐标",
                missingText: err,
                data: {
                    source: state.moveDraft.source,
                    coordinateId: state.moveDraft.coordinateId,
                    x: state.moveDraft.x,
                    y: state.moveDraft.y,
                    z: state.moveDraft.z
                }
            });
        }
    }

    /**
     * @returns {void}
     */
    function updateMoveTarget() {
        const manual = state.moveDraft.source === "manual";
        elements.moveSourceSaved?.setAttribute("aria-pressed", String(!manual));
        elements.moveSourceManual?.setAttribute("aria-pressed", String(manual));
        if (elements.moveSavedTarget) elements.moveSavedTarget.hidden = manual;
        if (elements.moveManualTarget) elements.moveManualTarget.hidden = !manual;
        if (manual) {
            const valid = Move.validateDraft(state.moveDraft, state.coordinates).length === 0;
            if (elements.moveStagePill) {
                elements.moveStagePill.classList.toggle("is-warn", !valid);
            }
            if (elements.moveStageState) {
                elements.moveStageState.className = valid
                    ? "classify-node-tag is-req" : "classify-node-tag is-miss";
                elements.moveStageState.textContent = valid ? "必选" : "待填";
            }
            if (elements.moveManualNote) {
                elements.moveManualNote.textContent = valid
                    ? `${String(state.moveDraft.x).trim()}, ${String(state.moveDraft.y).trim()}, ${String(state.moveDraft.z).trim()} · 当前维度 · 精确站立到目标坐标`
                    : "输入角色双脚站立的整数坐标，任意一格支持整组粘贴三个数字。";
            }
            return;
        }
        const coordinate = state.coordinates.find(
            (point) => point.id === state.moveDraft.coordinateId
        );
        if (elements.moveStagePill) {
            elements.moveStagePill.classList.toggle("is-warn", !coordinate);
        }
        if (elements.moveStageState) {
            elements.moveStageState.className = coordinate
                ? "classify-node-tag is-req" : "classify-node-tag is-miss";
            elements.moveStageState.textContent = coordinate ? "必选" : "待填";
        }
        if (!coordinate) {
            elements.moveNote.textContent = state.coordinates.length
                ? "选择坐标页面中已保存的坐标点。" : "暂无坐标，请先到坐标页面添加。";
            return;
        }
        const dimension = coordinate.dimension ? ` · ${coordinate.dimension}` : " · 当前维度";
        const interact = state.moveOriginal?.steps?.[0]?.parameters?.interactWithTarget === "true";
        elements.moveNote.textContent = `${coordinate.x}, ${coordinate.y}, ${coordinate.z}`
            + dimension + (interact ? " · 走到目标方块交互距离内" : " · 精确到达目标方块");
    }

    /**
     * @returns {void}
     */
    function updateMoveControls() {
        const disabled = state.moveBusy || (state.moveLoading && !state.moveResourcesReady)
            || !state.moveResourcesReady || !Stowling.isConnected();
        const admin = canManageRuntime();
        const moveRunAllowed = canRunMove();
        const moveEditAllowed = canEditMove();
        const editingRunning = !admin && Boolean(state.moveDraft.id)
            && moveTaskRuns(state.moveDraft.id).length > 0;
        elements.moveFields.disabled = disabled || !moveEditAllowed;
        elements.newMove.hidden = !moveEditAllowed;
        elements.newMove.disabled = disabled || !moveEditAllowed;
        elements.refreshMove.disabled = state.moveBusy || state.moveLoading
            || !Stowling.isConnected();
        elements.moveDraftToggle.disabled = disabled;
        const recentRuns = Monitor.exportRuns(state.runs);
        for (const [id, row] of moveRows) {
            const unsaved = state.moveDraft.id === id && state.moveDirty;
            const runs = moveTaskRuns(id);
            const pending = state.movePendingRuns.get(id);
            const running = runs.length > 0;
            const stopBlocked = running && !admin;
            row.button.disabled = disabled;
            row.run.checked = pending ?? running;
            row.run.disabled = !Stowling.isConnected() || (state.moveLoading
                && !state.moveResourcesReady) || !state.moveResourcesReady || pending !== undefined
                || (!running && (state.moveBusy || unsaved || !moveRunAllowed))
                || stopBlocked;
            row.run.setAttribute("aria-busy", String(pending !== undefined));
            row.run.setAttribute("aria-label", `${running ? "关闭" : "开始"}任务`);
            row.run.title = stopBlocked ? "仅管理员可停止正在运行的任务"
                : !running && !moveRunAllowed ? "当前账号仅有查看权限"
                : unsaved && !running ? "修改保存后可开始任务"
                : running ? "关闭任务" : "开始任务";
            const lastRun = !running && pending === undefined
                ? recentRuns.find(run => run.taskId === id) : null;
            let status = pending !== undefined
                ? (pending ? "正在开始任务" : "正在关闭任务")
                : running ? runStateLabel(runs[0].state)
                : lastRun ? moveResultLabel(lastRun) : "未运行";
            if (unsaved) status += " · 未保存修改";
            row.status.className = lastRun ? "move-task-result" : "visually-hidden";
            if (row.status.textContent !== status) row.status.textContent = status;
        }
        elements.moveCoordinate.disabled = !moveEditAllowed
            || state.moveDraft.source !== "saved"
            || state.coordinates.length === 0;
        const manualDisabled = !moveEditAllowed || state.moveDraft.source !== "manual";
        if (elements.moveManualX) elements.moveManualX.disabled = manualDisabled;
        if (elements.moveManualY) elements.moveManualY.disabled = manualDisabled;
        if (elements.moveManualZ) elements.moveManualZ.disabled = manualDisabled;
        if (elements.moveSourceSaved) elements.moveSourceSaved.disabled = disabled || !moveEditAllowed;
        if (elements.moveSourceManual) elements.moveSourceManual.disabled = disabled || !moveEditAllowed;
        elements.removeMove.hidden = !state.moveDraft.id || !moveEditAllowed;
        elements.removeMove.disabled = disabled || !moveEditAllowed || editingRunning;
        syncMoveDisclosure();
        syncTaskSelectionPanelVisibility();
    }

    /**
     * @param {object} response
     * @param {string} existingId
     * @returns {void}
     */
    function applyMoveSave(response, existingId, preserveDirty = false) {
        const id = existingId || String(response?.taskId || "");
        const allTasks = Array.isArray(response?.tasks)
            ? response.tasks.map(Model.normalizeTask) : [];
        const tasks = allTasks.filter(Move.isMoveTask);
        const saved = tasks.find((task) => task.id === id);
        if (!id || !saved) {
            throw new Error("保存响应缺少任务编号或内容，请刷新任务列表");
        }
        if (state.moveLocalDraftId) {
            window.StowlingTaskDrafts?.remove(state.moveLocalDraftId);
            state.moveLocalDraftId = "";
        }
        state.moveRevision = String(response.revision || "");
        state.moveDraftRevision = state.moveRevision;
        state.moveOriginal = saved;
        state.moveTasks = tasks;
        if (preserveDirty) {
            state.moveDraft.id = saved.id;
        } else {
            state.moveDraft = Move.draftFromTask(saved);
            state.moveDirty = false;
        }
        state.moveDraftActive = false;
        if (!preserveDirty) syncMoveForm();
        renderMoveTaskList();
    }

    /** @returns {Promise<void>} */
    async function saveMoveTask() {
        if (state.moveBusy || state.moveLoading || state.moveSaving || !state.moveResourcesReady
                || !Stowling.isConnected() || !state.moveDirty) {
            return;
        }
        const version = state.moveEditVersion;
        const previousRevision = state.moveRevision;
        readMoveForm();
        const original = state.moveDraft.id
            ? state.moveTasks.find((task) => task.id === state.moveDraft.id) : null;
        if (state.moveDraft.id && !original) {
            page.showMessage("任务已不存在或流程已更改，请重新选择任务。", true);
            return;
        }
        let task;
        try {
            task = Move.createTask(state.moveDraft, state.coordinates, original);
        } catch (error) {
            page.showMessage(String(error.message || error), true);
            return;
        }
        state.moveSaving = true;
        try {
            page.showMessage("正在自动保存…");
            const payload = Model.payloadTask(task);
            const endpoint = "/v1/tasks";
            const response = task.id
                ? await Autosave.write(`${endpoint}/${encodeURIComponent(task.id)}`, "PUT",
                    {...payload, revision: state.moveDraftRevision},
                    () => Autosave.latestRevision(endpoint, state.moveOriginal,
                        (current) => current.tasks.map(Model.normalizeTask)
                            .find((item) => item.id === task.id)))
                : await Autosave.write(endpoint, "POST", payload);
            const preserveDirty = state.moveEditVersion !== version;
            applyMoveSave(response, task.id, preserveDirty);
            document.dispatchEvent(task.id
                ? new CustomEvent("stowling:tasks-changed", {
                    detail: {
                        source: "move",
                        action: "update",
                        previousRevision,
                        revision: state.moveRevision
                    }
                })
                : new Event("stowling:tasks-changed"));
            page.showMessage(preserveDirty ? "未保存修改" : "已自动保存");
        } catch (error) {
            page.showMessage(String(error.message || "自动保存失败，请刷新重试"), true);
            Stowling.handleError(error, "保存移动任务失败");
        } finally {
            state.moveSaving = false;
            updateMoveControls();
        }
    }

    /**
     * @param {string} id
     * @returns {Array<object>}
     */
    function moveTaskRuns(id) {
        return Monitor.queueEntries(state.runs, state.queue, [])
            .filter(entry => entry.taskId === id && entry.run).map(entry => entry.run);
    }

    /**
     * @param {string} id
     * @param {boolean} [enabled]
     * @returns {Promise<void>}
     */
    async function queueMoveTask(id, enabled = true) {
        const row = moveRows.get(id);
        if (!row || row.run.disabled || !Stowling.isConnected()) return;
        state.movePendingRuns.set(id, enabled);
        updateMoveControls();
        try {
            if (enabled) {
                const response = await Stowling.request(
                    `/v1/tasks/${encodeURIComponent(id)}/runs`, {
                        method: "POST",
                        headers: { "Content-Type": "application/json" },
                        body: JSON.stringify({})
                    });
                Stowling.showToast(response?.state === "QUEUED"
                    ? "任务已加入队列" : "任务已开始运行");
            } else {
                for (const run of moveTaskRuns(id)) {
                    await Stowling.request(
                        `/v1/task-runs/${encodeURIComponent(run.runId)}/cancel`,
                        {method: "POST"});
                }
                Stowling.showToast("已请求关闭移动任务");
            }
            await loadRuns();
        } catch (error) {
            Stowling.handleError(error, enabled ? "开始移动任务失败" : "关闭移动任务失败");
            await loadRuns();
            if (enabled) page.startFailed(row.run, error);
        } finally {
            state.movePendingRuns.delete(id);
            updateMoveControls();
        }
    }

    /**
     * @returns {Promise<void>}
     */
    async function deleteMoveTask() {
        if (state.moveBusy || state.moveLoading || state.moveSaving || !state.moveResourcesReady
                || !Stowling.isConnected() || !state.moveFormOpen || !state.moveDraft.id) {
            return;
        }
        const original = state.moveTasks.find((task) => task.id === state.moveDraft.id);
        if (!original || !Move.isMoveTask(original)) {
            page.showMessage("任务已不存在或流程已更改，请刷新任务列表。", true);
            return;
        }
        const warning = state.moveDirty ? "未保存的修改也会丢弃。" : "";
        if (!window.confirm(`删除移动任务“${original.name}”？${warning}`
                + "已排队或正在运行的任务不会被取消。")) {
            return;
        }
        state.moveBusy = true;
        updateMoveControls();
        let deleted = false;
        try {
            const response = await Stowling.request(
                `/v1/tasks/${encodeURIComponent(original.id)}`, {
                    method: "DELETE",
                    headers: { "Content-Type": "application/json" },
                    body: JSON.stringify({ revision: state.moveRevision })
                }
            );
            if (!Array.isArray(response?.tasks) || !response.revision
                    || response.tasks.some((task) => task.id === original.id)) {
                throw new Error("删除响应不完整，请刷新任务列表确认结果");
            }
            state.moveRevision = String(response.revision);
            state.moveTasks = response.tasks.map(Model.normalizeTask).filter(Move.isMoveTask);
            state.moveDraft = Move.newDraft();
            state.moveDirty = false;
            state.moveDraftActive = false;
            state.moveFormOpen = false;
            syncMoveForm();
            renderMoveTaskList();
            deleted = true;
            Stowling.showToast("移动任务已删除");
        } catch (error) {
            page.showMessage(String(error.message || "删除失败，请刷新重试"), true);
            Stowling.handleError(error, "删除移动任务失败");
        } finally {
            state.moveBusy = false;
            updateMoveControls();
            if (deleted) {
                elements.newMove.focus();
                document.dispatchEvent(new Event("stowling:tasks-changed"));
            }
        }
    }

    /**
     * @returns {Promise<void>}
     */
    async function loadAll() {
        const requestId = ++state.runRequestId;
        try {
            const [modules, runs, diagnostics] = await Promise.all([
                Stowling.request("/v1/task-modules"),
                Stowling.request("/v1/task-runs"),
                window.StowlingScanDiagnostics?.history().catch(() => null)
            ]);
            state.modules = Array.isArray(modules?.modules) ? modules.modules : [];
            if (requestId <= state.lastRunResponseId) return;
            if (diagnostics) {
                state.scans = Array.isArray(diagnostics.scans) ? diagnostics.scans : [];
                state.scanSession = String(diagnostics.session || "");
            }
            state.runs = Array.isArray(runs?.runs) ? runs.runs : [];
            state.activity = runs?.activity;
            state.queue = Array.isArray(runs?.queue) ? runs.queue : [];
            state.triggerStatuses = Array.isArray(runs?.triggers) ? runs.triggers : [];
            renderRuntime();
            renderQueue();
            appendMonitorLogs();
            showMonitorSync();
            state.lastRunResponseId = requestId;
            updateMoveControls();
            notifyTaskRuns();
        } catch (error) {
            Stowling.handleError(error, "读取运行状态失败");
        } finally {
            scheduleMonitorPoll();
        }
    }

    /**
     * @param {object} run
     * @returns {boolean}
     */
    function isActiveRun(run) {
        return [
            "RUNNING",
            "WAITING",
            "INTERRUPTING",
            "INTERRUPTION_FAILED"
        ].includes(run.state);
    }

    /**
     * @param {string} state
     * @returns {string}
     */
    function runStateLabel(state) {
        const labels = {
            QUEUED: "排队中",
            RUNNING: "运行中",
            WAITING: "等待中",
            INTERRUPTING: "正在中断",
            INTERRUPTION_FAILED: "中断收尾失败，队列暂停",
            SUCCEEDED: "已完成",
            FAILED: "失败",
            SKIPPED: "已跳过",
            PREEMPTED: "已中断",
            CANCELLED: "已取消"
        };
        return labels[state] || String(state || "");
    }

    /** @returns {void} */
    function notifyTaskRuns() {
        document.dispatchEvent(new CustomEvent("stowling:task-runs-updated", {
            detail: { runs: state.runs, queue: state.queue, triggers: state.triggerStatuses }
        }));
    }

    /** @param {object} run @returns {string} */
    function moveResultLabel(run) {
        if (run.state === "SUCCEEDED") return "已到达";
        if (run.state === "CANCELLED") return "已取消移动";
        if (run.state === "FAILED") {
            const reason = runStateMessage(run).replace(/^第 [\d.]+ 步（[^）]+）执行失败[:：]\s*/, "").trim();
            return reason ? `移动失败：${reason}` : "移动失败";
        }
        return runStateLabel(run.state);
    }

    /**
     * @param {object} run
     * @returns {string}
     */
    function runStateMessage(run) {
        const message = String(run.message || "")
            .replace("no marker container selected", "未选择标记容器（缺少前序选择结果）")
            .replace("no container selected", "未选择容器（缺少前序选择结果）")
            .replace("no storage target selected", "未选择存储位（缺少前序选择结果）")
            .replace(/第 ([\d.]+) 步（([^）]+)）/g, (match, path, moduleId) => {
                const module = state.modules.find((item) => item.id === moduleId);
                return module ? `第 ${path} 步（${module.name}）` : match;
            });
        if (run.state === "INTERRUPTING") {
            return message ? `${message}，队列暂停` : "正在执行中断收尾，队列暂停";
        }
        return run.state === "INTERRUPTION_FAILED"
            ? (message || "中断收尾失败")
                + "；队列暂停，请重试收尾，或确认导航停止并处理受管物品后跳过。"
                + "人工接手后也可强制停止。"
            : message;
    }

    /**
     * @returns {boolean}
     */
    function hasLiveRuns() {
        return state.queue.length > 0 || state.runs.some(isActiveRun);
    }

    let syncHandle = null;

    /**
     * @returns {void}
     */
    function scheduleMonitorPoll() {
        window.clearTimeout(state.monitorTimer);
        state.monitorTimer = 0;
        if (syncHandle) {
            syncHandle.setActiveHint(hasLiveRuns());
            return;
        }
        if (document.visibilityState === "hidden") {
            return;
        }
        const delay = hasLiveRuns() ? 1200 : 6000;
        state.monitorTimer = window.setTimeout(() => {
            updateMoveControls();
            if (document.visibilityState === "hidden") {
                return;
            }
            if (Stowling.isConnected()) {
                void loadRuns();
            } else {
                elements.monitorMessage.textContent = "未连接 · 等待同步";
                elements.monitorMessage.classList.add("is-stale");
                scheduleMonitorPoll();
            }
        }, delay);
    }

    /**
     * @param {{ runtime?: boolean, scans?: boolean }} [options]
     * @returns {Promise<void>}
     */
    async function loadRuns(options = {}) {
        const fetchRuntime = options?.runtime !== false;
        const fetchScans = options?.scans !== false;
        if (!fetchRuntime && !fetchScans) return;
        const requestId = ++state.runRequestId;
        try {
            const [runtime, diagnostics] = await Promise.allSettled([
                fetchRuntime ? Stowling.request("/v1/task-runs") : Promise.resolve(null),
                fetchScans ? window.StowlingScanDiagnostics.history() : Promise.resolve(null)
            ]);
            if (requestId <= state.lastRunResponseId) return;
            if (fetchScans && diagnostics.status === "fulfilled" && diagnostics.value) {
                state.scans = diagnostics.value.scans || [];
                state.scanSession = diagnostics.value.session;
            }
            if (fetchRuntime) {
                if (runtime.status === "rejected") throw runtime.reason;
                const response = runtime.value;
                state.runs = Array.isArray(response?.runs) ? response.runs : [];
                state.activity = response?.activity;
                state.queue = Array.isArray(response?.queue)
                    ? response.queue
                    : [];
                state.triggerStatuses = Array.isArray(response?.triggers)
                    ? response.triggers
                    : [];
                const liveRunIds = new Set(
                    [...state.runs.filter(isActiveRun), ...state.queue]
                        .map((run) => String(run?.runId || ""))
                        .filter(Boolean)
                );
                for (const runId of [...state.stopArmedRuns]) {
                    if (!liveRunIds.has(runId)) {
                        state.stopArmedRuns.delete(runId);
                    }
                }
                renderRuntime();
                renderQueue();
                notifyTaskRuns();
            }
            appendMonitorLogs();
            showMonitorSync();
            state.lastRunResponseId = requestId;
            updateMoveControls();
        } catch (error) {
            if (requestId <= state.lastRunResponseId) return;
            elements.monitorMessage.textContent = "同步失败 · 显示上次状态";
            elements.monitorMessage.classList.add("is-stale");
            Stowling.handleError(error, "读取运行状态失败");
        } finally {
            if (typeof scheduleMonitorPoll === "function") {
                scheduleMonitorPoll();
            }
        }
    }

    /**
     * @returns {void}
     */
    function renderRuntime() {
        const wasOpen = elements.runtime.querySelector(".task-run-history")?.open;
        elements.runtime.replaceChildren();
        const runs = state.runs.filter((run) => run.state !== "QUEUED");
        const activeRuns = runs.filter(isActiveRun);
        const historyRuns = runs.filter((run) => !isActiveRun(run));
        const current = Stowling.element("section", "task-run-group");
        current.append(Stowling.element("h3", "task-run-group-title", "当前执行"));
        if (activeRuns.length === 0) {
            current.append(Stowling.emptyState("当前空闲，没有正在执行的任务"));
        } else {
            for (const run of activeRuns) {
                current.append(runtimeCard(run));
            }
        }
        elements.runtime.append(current);
        if (historyRuns.length > 0) {
            const history = Stowling.element("details", "task-run-history");
            history.open = wasOpen ?? activeRuns.length === 0;
            history.append(Stowling.element(
                "summary", "", `最近记录 · ${historyRuns.length} 次`
            ));
            const records = Stowling.element("div", "task-run-group");
            for (const run of historyRuns) {
                records.append(runtimeCard(run));
            }
            history.append(records);
            elements.runtime.append(history);
        }
    }

    /**
     * @param {object} run
     * @returns {HTMLElement}
     */
    function runtimeCard(run) {
        const failed = run.state === "FAILED" || run.state === "INTERRUPTION_FAILED";
        const card = Stowling.element("article", "task-card task-run-card");
        card.classList.toggle("is-failed", failed);
        const heading = Stowling.element("div", "task-run-heading");
        heading.append(
            Stowling.element("strong", "", run.taskName),
            Stowling.element("span", "task-state-tag", runStateLabel(run.state))
        );
        const meta = Stowling.element("p", "task-run-meta");
        if (Number(run.totalSteps) > 1) {
            meta.append(Stowling.element(
                "span", "", `已完成 ${run.completedSteps} / ${run.totalSteps} 步`
            ));
        }
        const message = Stowling.element("p", "task-run-message", runStateMessage(run));
        if (failed) {
            message.prepend(Stowling.element("strong", "", "失败原因："));
        }
        card.append(heading, meta, message);
        if (failed && /no marker container selected|未选择标记容器/.test(run.message || "")) {
            card.append(Stowling.element(
                "p", "task-reference-hint",
                "请检查目标引用：固定缓存箱选它的已保存坐标；"
                    + "使用标记容器则需先扫描分类标记并选择标记容器。"
            ));
        }
        const footer = Stowling.element("div", "task-run-footer");
        footer.append(Stowling.element(
            "span", "muted compact-help", Stowling.formatDate(run.updatedAt)
        ));
        const actions = Stowling.element("div", "action-row");
        if (!canManageRuntime()) {
            footer.append(actions);
            card.append(footer);
            return card;
        }
        if (run.state === "INTERRUPTION_FAILED") {
            const retry = Stowling.element("button", "primary compact", retryLabel(run));
            retry.type = "button";
            retry.addEventListener("click", () => { void retryInterruption(run); });
            const skip = Stowling.element("button", "secondary compact", "尝试跳过收尾");
            skip.type = "button";
            skip.addEventListener("click", () => { void skipInterruption(run.runId); });
            actions.append(retry, skip);
        } else if (isActiveRun(run)) {
            const cancel = Stowling.element("button", "secondary compact", "取消任务");
            cancel.type = "button";
            cancel.addEventListener("click", () => { void cancelRun(run.runId); });
            actions.append(cancel);
        }
        if (isActiveRun(run)) {
            actions.append(forceStopButton(run.runId));
        }
        footer.append(actions);
        card.append(footer);
        return card;
    }

    /**
     * @param {object} entry
     * @returns {{label: string, tone: string, icon: string}}
     */
    function queueStateInfo(entry) {
        if (entry.kind === "trigger") {
            if (entry.state === "RUNNING") {
                return { label: "运行中", tone: "running", icon: "pulse" };
            }
            if (entry.state === "ERROR") {
                return { label: "异常", tone: "error", icon: "stop" };
            }
            return { label: "等待中", tone: "waiting", icon: "clock" };
        }
        if (entry.state === "RUNNING") {
            return { label: "运行中", tone: "running", icon: "pulse" };
        }
        if (entry.state === "INTERRUPTING") {
            return { label: "正在停止", tone: "stopping", icon: "stop" };
        }
        if (entry.state === "INTERRUPTION_FAILED") {
            return { label: "停止失败", tone: "error", icon: "stop" };
        }
        return { label: "等待中", tone: "waiting", icon: "clock" };
    }

    /**
     * @param {string} kind
     * @returns {SVGElement}
     */
    function queueStatusIcon(kind) {
        const ns = "http://www.w3.org/2000/svg";
        const svg = document.createElementNS(ns, "svg");
        svg.setAttribute("aria-hidden", "true");
        svg.setAttribute("viewBox", "0 0 24 24");
        svg.setAttribute("fill", "none");
        svg.setAttribute("stroke", "currentColor");
        svg.setAttribute("stroke-width", "2");
        svg.setAttribute("stroke-linecap", "round");
        svg.setAttribute("stroke-linejoin", "round");
        if (kind === "pulse") {
            const path = document.createElementNS(ns, "path");
            path.setAttribute("d", "M2 13h5l3-8 4 14 3-8 2 2h3");
            svg.append(path);
        } else {
            const circle = document.createElementNS(ns, "circle");
            circle.setAttribute("cx", "12");
            circle.setAttribute("cy", "12");
            circle.setAttribute("r", "8.5");
            const path = document.createElementNS(ns, "path");
            path.setAttribute("d", kind === "clock" ? "M12 7v5l3 2" : "M9 12h6");
            svg.append(circle, path);
        }
        return svg;
    }

    /**
     * @param {object | null | undefined} run
     * @returns {boolean}
     */
    function isStopArmed(run) {
        if (!run?.runId) return false;
        return state.stopArmedRuns.has(run.runId)
            || run.state === "INTERRUPTING"
            || run.state === "INTERRUPTION_FAILED";
    }

    /**
     * @param {object} entry
     * @returns {HTMLButtonElement}
     */
    function queueStopButton(entry) {
        const run = entry.run;
        const armed = isStopArmed(run);
        const button = Stowling.element("button", "rail-stop-button");
        button.type = "button";
        button.dataset.stopStage = armed ? "force" : "stop";
        const label = armed
            ? `强制停止：${entry.taskName}`
            : `停止任务：${entry.taskName}`;
        button.setAttribute("aria-label", label);
        button.title = armed ? "再次点击强制停止" : "停止任务（再次点击强制停止）";
        const ns = "http://www.w3.org/2000/svg";
        const svg = document.createElementNS(ns, "svg");
        svg.setAttribute("aria-hidden", "true");
        svg.setAttribute("viewBox", "0 0 24 24");
        svg.setAttribute("fill", "none");
        svg.setAttribute("stroke", "currentColor");
        svg.setAttribute("stroke-width", "2.2");
        svg.setAttribute("stroke-linecap", "round");
        const path = document.createElementNS(ns, "path");
        path.setAttribute("d", "M6 6 18 18M18 6 6 18");
        svg.append(path);
        button.append(svg);
        button.addEventListener("click", () => { void stopQueueRun(entry); });
        return button;
    }

    /**
     * @param {object} entry
     * @returns {Promise<void>}
     */
    async function stopQueueRun(entry) {
        const run = entry?.run;
        if (!run?.runId) return;
        const runId = run.runId;
        if (isStopArmed(run)) {
            await forceStopRun(runId, { confirm: false });
            return;
        }
        state.stopArmedRuns.add(runId);
        renderQueue();
        const ok = await cancelRun(runId);
        if (!ok) {
            state.stopArmedRuns.delete(runId);
            renderQueue();
            return;
        }
        if (state.stopArmedRuns.has(runId)) {
            Stowling.showToast("已请求停止，再次点击 × 可强制停止");
        }
    }

    /**
     * @returns {void}
     */
    function renderQueue() {
        document.dispatchEvent(new CustomEvent("stowling:refresh-task-status", {
            detail: {
                pending: [...state.runs.filter(isActiveRun), ...state.queue],
                triggers: state.triggerStatuses
            }
        }));
        const scrollTop = elements.queueList.scrollTop;
        elements.queueList.replaceChildren();
        const entries = Monitor.queueEntries(
            state.runs, state.queue, state.triggerStatuses
        );
        if (entries.length === 0 && state.lastRunResponseId > 0) {
            elements.queueList.append(Stowling.emptyState("暂无排队或监听任务"));
        }
        for (const entry of entries) {
            const card = Stowling.element("article", "rail-queue-card");
            card.dataset.priority = entry.priority;
            card.dataset.kind = entry.kind;
            if (entry.message) {
                card.title = entry.message;
            }
            const main = Stowling.element("div", "rail-queue-main");
            const name = Stowling.element("strong", "rail-task-name", entry.taskName);
            const info = queueStateInfo(entry);
            const stateNode = Stowling.element("span", "rail-state");
            stateNode.dataset.tone = info.tone;
            stateNode.append(queueStatusIcon(info.icon), document.createTextNode(info.label));
            main.append(name, stateNode);
            card.append(main);
            if (canManageRuntime() && entry.run) {
                card.append(queueStopButton(entry));
            }
            if (canManageRuntime() && entry.run?.state === "INTERRUPTION_FAILED") {
                const actions = Stowling.element("div", "rail-card-actions");
                actions.append(
                    railAction(retryLabel(entry.run), () => void retryInterruption(entry.run)),
                    railAction("尝试跳过", () => void skipInterruption(entry.run.runId))
                );
                card.append(actions);
            }
            elements.queueList.append(card);
        }
        elements.queueList.scrollTop = scrollTop;
    }

    /**
     * @param {string} label
     * @param {() => void} action
     * @returns {HTMLButtonElement}
     */
    function railAction(label, action) {
        const button = Stowling.element("button", "ghost compact", label);
        button.type = "button";
        button.addEventListener("click", action);
        return button;
    }

    /**
     * @param {string} runId
     * @returns {HTMLButtonElement}
     */
    function forceStopButton(runId) {
        const button = railAction("强制停止", () => void forceStopRun(runId));
        button.classList.add("danger-action");
        return button;
    }

    /**
     * @param {string} value
     * @returns {string}
     */
    function listeningStateLabel(value) {
        const labels = {
            IDLE: "监听中", RUNNING: "监听 · 已触发",
            COOLDOWN: "监听 · 冷却中", ERROR: "监听异常"
        };
        return labels[value] || "监听中";
    }

    /**
     * @returns {void}
     */
    function showMonitorSync() {
        elements.monitorMessage.textContent = "已同步 · "
            + new Date().toLocaleTimeString("zh-CN", { hour12: false });
        elements.monitorMessage.classList.remove("is-stale");
    }

    /**
     * @param {object} run
     * @returns {number}
     */
    function runScoreTime(run) {
        const ms = Date.parse(String(run?.updatedAt || run?.startedAt || ""));
        return Number.isFinite(ms) ? ms : 0;
    }

    /**
     * @returns {object | null}
     */
    function progressTargetRun() {
        const runs = state.runs.filter((run) => run && run.state !== "QUEUED");
        const activePriority = ["RUNNING", "INTERRUPTING", "INTERRUPTION_FAILED", "WAITING"];
        for (const targetState of activePriority) {
            const matched = runs.find((run) => run.state === targetState);
            if (matched) {
                return matched;
            }
        }
        const queued = state.queue.find((run) => run && run.state === "QUEUED")
            || state.runs.find((run) => run && run.state === "QUEUED");
        if (queued) {
            return queued;
        }
        let latest = null;
        let latestMs = -Infinity;
        for (const run of runs) {
            const score = runScoreTime(run);
            if (!latest || score > latestMs) {
                latest = run;
                latestMs = score;
            }
        }
        return latest;
    }

    /**
     * @param {object} run
     * @returns {string}
     */
    function progressStatusText(run) {
        if (run.state === "INTERRUPTION_FAILED") return "收尾失败";
        if (run.state === "WAITING" && /已暂停|进食安全节点/.test(run.message)) return "已暂停";
        return runStateLabel(run.state);
    }

    /**
     * @param {object} run
     * @param {number} segmentCount
     * @returns {{tone: string, filled: number, label: string, title?: string}}
     */
    function progressMeterState(run, segmentCount) {
        const refresh = Monitor.refreshProgress(run);
        if (refresh) {
            const { title, done, total } = refresh;
            const completed = total ? Math.min(done, total) : 0;
            const percent = total ? Math.round(completed * 100 / total) : 0;
            return {
                title,
                tone: total ? (completed > 0 ? "running" : "flowing") : "flowing",
                filled: total ? Math.floor(segmentCount * completed / total) : 0,
                label: total ? `${completed} / ${total}（${percent}%）` : "扫描中"
            };
        }
        const restock = Monitor.restockProgress?.(run);
        if (restock) {
            const { done, total, label, detail } = restock;
            return {
                tone: done > 0 ? "running" : "flowing",
                filled: done > 0 ? Math.floor(segmentCount * done / total) : 0,
                label,
                detail
            };
        }
        const label = progressStatusText(run);
        if (run.state === "QUEUED") return { tone: "queued", filled: 0, label };
        if (run.state === "SUCCEEDED") return { tone: "succeeded", filled: segmentCount, label };
        const total = run.totalSteps;
        const done = run.completedSteps;
        const known = Number.isInteger(total) && Number.isInteger(done) && done >= 0
            && (total > 1 || (total === 1 && run.state === "RUNNING"));
        const completed = known ? Math.min(done, total) : 0;
        const filled = known ? Math.floor(segmentCount * completed / total) : 0;
        const percent = known ? Math.round(completed * 100 / total) : 0;
        const tone = {
            FAILED: "failed", INTERRUPTION_FAILED: "failed",
            CANCELLED: "cancelled", PREEMPTED: "cancelled", SKIPPED: "cancelled",
            WAITING: !known && /^正在/.test(run.message) ? "flowing" : "warning",
            INTERRUPTING: "warning"
        }[run.state] || (known ? (completed > 0 ? "running" : "flowing") : "flowing");
        return { tone, filled, label: known ? `${label} · ${completed} / ${total}（${percent}%）` : label };
    }

    /**
     * @returns {void}
     */
    function renderTaskProgress() {
        if (!elements.progressLabel || !elements.progressValue || !elements.progressSegments) {
            return;
        }
        const run = progressTargetRun();
        const segments = Array.from(elements.progressSegments.children);
        const segmentCount = segments.length;
        if (!run) {
            elements.progressLabel.textContent = "暂无运行任务";
            elements.progressValue.textContent = "空闲";
            elements.progressSegments.dataset.state = "idle";
            for (const segment of segments) {
                segment.classList.remove("is-filled");
            }
            if (elements.progressDetail) {
                elements.progressDetail.textContent = "";
                elements.progressDetail.hidden = true;
            }
            return;
        }
        const { title, tone, filled, label, detail: meterDetail } = progressMeterState(run, segmentCount);
        elements.progressLabel.textContent = title || String(run.taskName || "当前任务");
        elements.progressValue.textContent = label;
        elements.progressSegments.dataset.state = tone;
        segments.forEach((segment, index) => {
            segment.classList.toggle("is-filled", index < filled);
        });
        if (elements.progressDetail) {
            const detail = title ? "" : (meterDetail || Monitor.progressMessage(run));
            elements.progressDetail.textContent = detail;
            elements.progressDetail.hidden = !detail;
            if (elements.progressDetail.dataset) {
                elements.progressDetail.dataset.state = tone;
            }
        }
    }

    /**
     * @returns {void}
     */
    function appendMonitorLogs() {
        renderTaskProgress();
        const admin = canManageRuntime();
        elements.exportLogs.hidden = !admin;
        elements.clearLogs.hidden = !admin;
        elements.exportLogs.disabled = !admin || (Monitor.exportRuns(state.runs).length === 0
            && state.scans.length === 0);
        elements.fullExportLogs.hidden = !admin;
        elements.fullExportLogs.disabled = !admin || Boolean(state.exportingArchive);
        if (Array.isArray(state.activity)) {
            const changed = taskLogs.syncActivity(state.activity, {session: state.scanSession, scans: state.scans});
            if (changed || elements.logList.childElementCount === 0) renderMonitorLogs();
            return;
        }
        const added = taskLogs.ingest(state.runs, state.queue);
        const scansAdded = taskLogs.ingestScans({session: state.scanSession, scans: state.scans});
        const revision = `${state.scanSession}:${state.scans.map(scan => scan.id).join(",")}`;
        const historyChanged = revision !== state.scanLogRevision;
        state.scanLogRevision = revision;
        if (added > 0 || scansAdded > 0 || historyChanged || elements.logList.childElementCount === 0) {
            renderMonitorLogs();
        }
    }

    const LOG_FILTER_OPTIONS = [
        { key: "all", label: "全部" },
        { key: "issue", label: "异常", isIssue: true },
        { key: "done", label: "完成" }
    ];

    /** @returns {void} */
    function ensureLogFilterControls() {
        if (!elements.logFilters || elements.logFilters.childElementCount > 0) return;
        for (const opt of LOG_FILTER_OPTIONS) {
            const btn = Stowling.element("button",
                opt.isIssue ? "log-filter-chip is-issue-chip" : "log-filter-chip",
                opt.label);
            btn.type = "button";
            btn.dataset.logFilter = opt.key;
            btn.setAttribute("aria-pressed", String(state.logFilter === opt.key));
            btn.addEventListener("click", () => {
                if (state.logFilter === opt.key) return;
                state.logFilter = opt.key;
                syncLogFilterButtons();
                renderMonitorLogs();
            });
            elements.logFilters.append(btn);
        }
    }

    /** @param {number} [issueCount] @returns {void} */
    function syncLogFilterButtons(issueCount = 0) {
        if (!elements.logFilters) return;
        for (const btn of elements.logFilters.querySelectorAll("[data-log-filter]")) {
            const key = btn.dataset.logFilter || "all";
            btn.setAttribute("aria-pressed", String(state.logFilter === key));
            if (key === "issue") {
                btn.textContent = issueCount > 0 ? `异常 (${issueCount})` : "异常";
            }
        }
    }

    /** @param {object} entry @returns {string} */
    function resolveLogTaskTone(entry) {
        if (entry.kind === "scan") return "blue";
        const taskId = String(entry.taskId || "").trim();
        if (taskId) {
            const card = document.querySelector(`#task-card-grid article.pickup-task-module[data-task-id="${CSS.escape(taskId)}"]`);
            if (card) {
                if (card.dataset.taskKind === "CLASSIFICATION") return "gold";
                const listId = card.parentElement?.id || "";
                if (listId === "auto-eat-list") return "amber";
                if (listId === "organize-zones-list" || listId === "refresh-cache-list") return "blue";
                if (listId === "material-task-list") return "gold";
                return "green";
            }
        }
        const name = String(entry.taskName || "");
        if (/进食|食物/.test(name)) return "amber";
        if (/分类(?!区)|收集/.test(name)) return "gold";
        if (/整理|刷新|缓存|扫描/.test(name)) return "blue";
        return "green";
    }

    /** @param {object} entry @param {boolean} warning @returns {{tone: string, category: string, badge: string}} */
    function classifyLogEntry(entry, warning, status) {
        if (entry.kind === "scan") {
            const isWarn = /失败|异常|跳过|阻挡/.test(status);
            return {
                tone: isWarn ? "warn" : "info",
                category: isWarn ? "issue" : "done",
                badge: isWarn ? "扫描异常" : "扫描记录"
            };
        }
        if (entry.state === "FAILED" || entry.state === "INTERRUPTION_FAILED") {
            return {
                tone: "err",
                category: "issue",
                badge: entry.state === "INTERRUPTION_FAILED" ? "收尾失败" : "执行失败"
            };
        }
        if (warning || entry.state === "SKIPPED" || entry.state === "PREEMPTED") {
            return {
                tone: "warn",
                category: "issue",
                badge: warning ? "异常提醒" : status
            };
        }
        if (entry.state === "RUNNING" || entry.state === "WAITING" || entry.state === "INTERRUPTING") {
            return { tone: "running", category: "other", badge: status };
        }
        if (entry.state === "SUCCEEDED") {
            return { tone: "ok", category: "done", badge: "已完成" };
        }
        return { tone: "info", category: "other", badge: status || "记录" };
    }

    /**
     * @returns {void}
     */
    function renderMonitorLogs() {
        ensureLogFilterControls();
        const admin = canManageRuntime();
        const { scrollTop, scrollHeight } = elements.logList;
        const previousCount = elements.logList.querySelectorAll(".rail-log-entry").length;
        const followLatest = previousCount === 0 || scrollTop <= 4;
        const entries = taskLogs.entries().reverse();
        elements.logList.replaceChildren();
        elements.exportLogs.hidden = !admin;
        elements.clearLogs.hidden = !admin;
        elements.clearLogs.disabled = !admin || state.clearingLogs || entries.length === 0;
        if (entries.length === 0) {
            syncLogFilterButtons(0);
            if (elements.logFootCount) elements.logFootCount.textContent = "运行日志";
            if (state.lastRunResponseId > 0) {
                elements.logList.append(Stowling.emptyState("暂无任务进度或扫描日志"));
            }
            elements.logList.scrollTop = 0;
            return;
        }
        const prepared = [];
        let previous;
        let issueCount = 0;
        for (const entry of entries) {
            const status = entry.kind === "scan" ? window.StowlingScanDiagnostics.label(entry)
                : progressStatusText(entry);
            const message = entry.kind === "scan" ? "" : Monitor.progressMessage(entry);
            const showStatus = ["FAILED", "INTERRUPTION_FAILED", "CANCELLED", "PREEMPTED", "SKIPPED"]
                .includes(entry.state) && message && !message.includes(status);
            const warning = entry.activityKind === "WARNING";
            const detail = warning ? "异常 · " + (message || "请查看详情")
                : showStatus ? `${status} · ${message}` : message || status;
            if (!entry.activityKind && entry.runId && previous?.runId === entry.runId && previous.detail === detail) continue;
            previous = { runId: entry.runId, detail };
            const visual = classifyLogEntry(entry, warning, status);
            if (visual.category === "issue") issueCount += 1;
            prepared.push({ entry, status, warning, detail, visual });
        }
        syncLogFilterButtons(issueCount);
        const visible = prepared.filter((item) => {
            if (state.logFilter === "issue") return item.visual.category === "issue";
            if (state.logFilter === "done") return item.visual.category === "done";
            return true;
        });
        if (elements.logFootCount) {
            elements.logFootCount.textContent = state.logFilter === "all"
                ? `运行日志 · ${visible.length} 条`
                : `已筛选 ${visible.length} / ${prepared.length} 条`;
        }
        if (visible.length === 0) {
            elements.logList.append(Stowling.emptyState("当前筛选条件下暂无日志记录"));
            elements.logList.scrollTop = 0;
            return;
        }
        for (const { entry, status, warning, detail, visual } of visible) {
            const row = Stowling.element("article", "rail-log-entry is-visual-card");
            row.dataset.logTone = visual.tone;
            row.classList.toggle("is-error", warning || [
                "FAILED", "INTERRUPTION_FAILED"
            ].includes(entry.state));
            const card = Stowling.element("div", "rail-log-card");
            const head = Stowling.element("div", "rail-log-card-head");
            const meta = Stowling.element("div", "rail-log-meta");
            const taskName = String(entry.taskName || "").trim();
            if (taskName) {
                const taskTag = Stowling.element("span", "rail-log-task", taskName);
                taskTag.dataset.taskTone = resolveLogTaskTone(entry);
                meta.append(taskTag);
            }
            const stateBadge = Stowling.element("span", "rail-log-state-badge", visual.badge);
            stateBadge.dataset.tone = visual.tone;
            meta.append(stateBadge);
            const time = Stowling.element("time", "rail-log-time");
            time.dateTime = entry.time;
            time.textContent = new Date(entry.time).toLocaleTimeString(
                "zh-CN", { hour12: false }
            );
            head.append(meta, time);
            const summaryText = !detail ? (taskName || status)
                : (taskName && detail.startsWith(taskName + " · "))
                    ? detail.slice(taskName.length + 3)
                    : detail;
            row.title = taskName ? `${taskName} · ${status}` : status;
            const body = Stowling.element("div", "rail-log-card-body");
            body.append(Stowling.element("p", "rail-log-text", summaryText));
            if (entry.kind === "scan" && admin) {
                const button = Stowling.element("button", "ghost rail-scan-export", "导出扫描日志");
                button.type = "button";
                button.disabled = !state.scans.some(scan => scan.id === entry.scanId);
                button.title = button.disabled ? "记录已轮换或游戏已重启，请重新扫描" : "导出扫描报告";
                button.addEventListener("click", async () => {
                    button.disabled = true;
                    try { await window.StowlingScanDiagnostics.download(entry.scanId); }
                    catch (error) { Stowling.handleError(error, "导出扫描日志失败"); }
                    finally {
                        button.disabled = !state.scans.some(scan => scan.id === entry.scanId);
                    }
                });
                body.append(button);
            }
            card.append(head, body);
            row.append(card);
            elements.logList.append(row);
        }
        if (followLatest) {
            elements.logList.scrollTop = 0;
        } else {
            const addedHeight = elements.logList.scrollHeight - scrollHeight;
            elements.logList.scrollTop = Math.max(0, scrollTop + addedHeight);
        }
    }

    /**
     * @returns {Promise<void>}
     */
    async function clearMonitorLogs() {
        if (state.clearingLogs || !Stowling.isConnected()) return;
        state.clearingLogs = true;
        elements.clearLogs.disabled = true;
        const requestId = ++state.runRequestId;
        try {
            const [runtime, diagnostics] = await Promise.all([
                Stowling.request("/v1/task-runs", { method: "DELETE" }),
                window.StowlingScanDiagnostics.clear()
            ]);
            state.lastRunResponseId = Math.max(
                state.lastRunResponseId,
                state.runRequestId,
                requestId
            );
            state.runs = Array.isArray(runtime?.runs) ? runtime.runs : [];
            state.activity = runtime?.activity;
            state.queue = Array.isArray(runtime?.queue) ? runtime.queue : [];
            state.triggerStatuses = Array.isArray(runtime?.triggers) ? runtime.triggers : [];
            state.scans = Array.isArray(diagnostics?.scans) ? diagnostics.scans : [];
            if (diagnostics?.session !== undefined) {
                state.scanSession = String(diagnostics.session || "");
            }
            state.scanLogRevision = `${state.scanSession}:${state.scans.map(scan => scan.id).join(",")}`;
            if (Array.isArray(state.activity)) {
                taskLogs.syncActivity(state.activity, {session: state.scanSession, scans: state.scans});
            } else {
                taskLogs.ingest(state.runs, state.queue);
                taskLogs.ingestScans({ session: state.scanSession, scans: state.scans });
                taskLogs.clear();
            }
            renderRuntime();
            renderQueue();
            renderTaskProgress();
            notifyTaskRuns();
            elements.exportLogs.disabled = Monitor.exportRuns(state.runs).length === 0
                && state.scans.length === 0;
            renderMonitorLogs();
            updateMoveControls();
        } catch (error) {
            Stowling.handleError(error, "清空任务进度失败");
            renderMonitorLogs();
        } finally {
            state.clearingLogs = false;
            elements.clearLogs.disabled = taskLogs.entries().length === 0;
            if (typeof scheduleMonitorPoll === "function") {
                scheduleMonitorPoll();
            }
        }
    }

    /**
     * @returns {Promise<void>}
     */
    async function exportMonitorLogs(full = false) {
        const {run, scan, meals} = full ? {} : Monitor.logExportTarget(state);
        if (scan) {
            try { await window.StowlingScanDiagnostics.download(scan.id); }
            catch (error) { Stowling.handleError(error, "导出扫描日志失败"); }
            return;
        }
        if (full ? state.exportingArchive : !run) return;
        try {
            let blob, modVersion, prefix;
            if (full) {
                state.exportingArchive = true;
                elements.fullExportLogs.disabled = true;
                const response = await fetch("/v1/task-diagnostics/archive", { cache: "no-store" });
                if (!response.ok || response.headers.get("Content-Type") !== "application/zip") {
                    throw new Error("未能下载诊断包，请确认当前仍以管理员身份登录");
                }
                blob = await response.blob();
                modVersion = response.headers.get("X-Stowling-Version");
                prefix = "stowling-diagnostics";
            } else {
                const { runId } = run;
                const readRun = id => Stowling.request(`/v1/task-diagnostics/run/${encodeURIComponent(id)}`);
                const batch = await readRun(runId);
                const mealLogs = [];
                for (const meal of meals) {
                    const log = await readRun(meal.runId).catch(() => null);
                    mealLogs.push({meal, log});
                }
                const text = Monitor.exportCurrentRun(batch, runId, run, mealLogs);
                blob = new Blob([text], { type: "text/plain;charset=utf-8" });
                modVersion = batch.context?.versions?.stowling;
                prefix = `stowling-task-log-${runId}`;
            }
            const date = new Date().toISOString().replace(/[:.]/g, "-");
            const version = String(modVersion || "unknown").replace(/[^a-zA-Z0-9._-]/g, "_");
            downloadLog(blob, `${prefix}-${version}-${date}.${full ? "zip" : "txt"}`);
        } catch (error) {
            Stowling.handleError(error, "导出日志失败，请重试");
        } finally {
            if (full) {
                state.exportingArchive = false;
                elements.fullExportLogs.disabled = false;
            }
        }
    }

    /**
     * @param {Blob} blob
     * @param {string} name
     * @returns {void}
     */
    function downloadLog(blob, name) {
        const url = URL.createObjectURL(blob);
        const link = document.createElement("a");
        link.href = url;
        link.download = name;
        document.body.append(link);
        link.click();
        link.remove();
        window.setTimeout(() => URL.revokeObjectURL(url), 1000);
    }

    /**
     * @param {string} runId
     * @returns {Promise<void>}
     */
    function retryLabel(run) {
        return Object.keys(run.storageToVerify || {}).length ? "核对后重试" : "重试收尾";
    }

    async function retryInterruption(run) {
        const runId = run.runId;
        const items = Object.entries(run.storageToVerify || {});
        if (items.length && !window.confirm("请核对箱子和背包，将以下未确认物品还原至本批操作前的位置，再确认重试。\n"
                + items.map(([item, count]) => item + " × " + count).join("\n"))) return;
        try {
            await Stowling.request(
                `/v1/task-runs/${encodeURIComponent(runId)}`
                    + "/retry-interruption",
                { method: "POST", ...(items.length ? {headers: {"Content-Type": "application/json"}, body: JSON.stringify({restoredStorage: run.storageToVerify})} : {}) }
            );
            await loadRuns();
            Stowling.showToast("正在重新执行中断收尾");
        } catch (error) {
            Stowling.handleError(error, "重试中断收尾失败");
        }
    }

    /**
     * @param {string} runId
     * @returns {Promise<void>}
     */
    async function skipInterruption(runId) {
        const confirmed = window.confirm(
            "只有确认导航已停止，且任务管理物品已处理完毕，"
            + "后端才允许跳过中断收尾。跳过不会再次自动收尾。"
            + "确认现在尝试跳过？"
        );
        if (!confirmed) {
            return;
        }
        try {
            await Stowling.request(
                `/v1/task-runs/${encodeURIComponent(runId)}`
                    + "/skip-interruption",
                { method: "POST" }
            );
            await loadRuns();
            Stowling.showToast("已跳过中断收尾");
        } catch (error) {
            Stowling.handleError(error, "跳过中断收尾失败");
        }
    }

    /**
     * @param {string} runId
     * @returns {Promise<boolean>}
     */
    async function cancelRun(runId) {
        try {
            await Stowling.request(
                `/v1/task-runs/${encodeURIComponent(runId)}/cancel`,
                { method: "POST" }
            );
            await loadRuns();
            return true;
        } catch (error) {
            Stowling.handleError(error, "取消任务失败");
            return false;
        }
    }

    /**
     * @param {string} runId
     * @param {{confirm?: boolean}} [options]
     * @returns {Promise<void>}
     */
    async function forceStopRun(runId, options = {}) {
        if (options.confirm !== false) {
            const confirmed = window.confirm(
                "强制停止将结束本次运行并跳过剩余收尾。请确认已接手背包、"
                + "光标上的物品和临时潜影盒。已发往服务器的操作仍可能生效。"
            );
            if (!confirmed) return;
        }
        try {
            await Stowling.request(
                `/v1/task-runs/${encodeURIComponent(runId)}/force-stop`,
                { method: "POST" }
            );
            state.stopArmedRuns.delete(runId);
            await loadRuns();
            Stowling.showToast("已请求强制停止");
        } catch (error) {
            Stowling.handleError(error, "强制停止任务失败");
        }
    }

    document.addEventListener("stowling:auto-task-count", (event) => {
        state.autoTaskCount = Number(event.detail?.count || 0);
        state.autoDraftActive = event.detail?.draftActive === true;
        syncMoveDisclosure();
        syncTaskSelectionPanelVisibility();
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:auto-eat-task-count", (event) => {
        state.autoEatTaskCount = Number(event.detail?.count || 0);
        state.autoEatDraftActive = event.detail?.draftActive === true;
        syncMoveDisclosure();
        syncTaskSelectionPanelVisibility();
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:material-task-count", (event) => {
        state.materialTaskCount = event.detail.count;
        state.materialDraftActive = event.detail.draftActive;
        syncMoveDisclosure();
        syncTaskSelectionPanelVisibility();
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:organize-task-count", ({detail}) => {
        state.organizeCount = detail.count;
        state.organizeDraft = detail.draftActive;
        syncMoveDisclosure();
        syncTaskSelectionPanelVisibility();
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:organize-tasks-changed", handleRelatedTasksChanged, window.Stowling?.pageEvents);
    document.addEventListener("stowling:refresh-task-count", (event) => {
        state.refreshTaskCount = event.detail.count;
        state.refreshDraftActive = event.detail.draftActive;
        syncMoveDisclosure();
        syncTaskSelectionPanelVisibility();
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:craft-restock-task-count", (event) => {
        state.craftRestockTaskCount = event.detail.count;
        state.craftRestockDraftActive = event.detail.draftActive;
        syncMoveDisclosure();
        syncTaskSelectionPanelVisibility();
    }, window.Stowling?.pageEvents);
    /** @param {Event} event @returns {void} */
    function handleRelatedTasksChanged(event) {
        const detail = event?.detail;
        if (detail?.action === "update") {
            if (state.moveRevision === detail.previousRevision) {
                state.moveRevision = detail.revision;
            }
            if (state.moveDraftRevision === detail.previousRevision) {
                state.moveDraftRevision = detail.revision;
            }
            return;
        }
        void loadMoveResources();
        void loadRuns();
    }

    document.addEventListener("stowling:refresh-tasks-changed", handleRelatedTasksChanged, window.Stowling?.pageEvents);
    document.addEventListener("stowling:craft-restock-tasks-changed", handleRelatedTasksChanged, window.Stowling?.pageEvents);
    document.addEventListener("stowling:material-tasks-changed", handleRelatedTasksChanged, window.Stowling?.pageEvents);
    document.addEventListener("stowling:auto-eat-tasks-changed", handleRelatedTasksChanged, window.Stowling?.pageEvents);
    document.addEventListener("stowling:auto-tasks-changed", handleRelatedTasksChanged, window.Stowling?.pageEvents);
    document.addEventListener("stowling:task-switch-changed", ({detail}) => {
        if (state.moveRevision === detail.previousRevision) state.moveRevision = detail.revision;
        if (state.moveDraftRevision === detail.previousRevision) {
            state.moveDraftRevision = detail.revision;
        }
        void loadRuns();
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:monitor-refresh", () => void loadRuns(), window.Stowling?.pageEvents);
    page.bindEntry(elements.newMove, () => state.moveDraftActive, () => selectMoveTask());
    elements.moveDraftToggle.addEventListener("click", toggleMoveDraft);
    elements.refreshMove.addEventListener("click", () => void loadMoveResources());
    elements.moveSourceSaved?.addEventListener("click", () => setMoveSource("saved"));
    elements.moveSourceManual?.addEventListener("click", () => setMoveSource("manual"));
    Stowling.bindCoordinateInputs?.(
        elements.moveManualX, elements.moveManualY, elements.moveManualZ
    );
    elements.moveForm.addEventListener("input", () => {
        state.moveEditVersion += 1;
        readMoveForm();
        state.moveDirty = true;
        saveMoveLocalDraft();
        page.changed();
        updateMoveTarget();
        updateMoveControls();
    });
    window.StowlingTaskDrafts?.register("move", {
        open(saved, options = {}) {
            if (state.moveBusy || state.moveLoading || state.moveSaving || !state.moveResourcesReady
                    || !Stowling.isConnected()) return;
            if (!page.switchDraft(state.moveDirty, Boolean(state.moveLocalDraftId && window.StowlingTaskDrafts?.get(state.moveLocalDraftId)))) return;
            state.moveOriginal = null;
            state.moveDraftRevision = state.moveRevision;
            state.moveDraft = {
                ...Move.newDraft(),
                source: saved.data?.source === "manual" ? "manual" : "saved",
                coordinateId: saved.data?.coordinateId || "",
                x: saved.data?.x || "",
                y: saved.data?.y || "",
                z: saved.data?.z || ""
            };
            state.moveLocalDraftId = saved.id;
            state.moveDirty = true;
            state.moveDraftActive = true;
            state.moveFormOpen = true;
            page.claim();
            syncMoveForm();
            renderMoveTaskList();
            const err = Move.validateDraft(state.moveDraft, state.coordinates)[0];
            if (err) {
                page.showMessage(err, Boolean(options.locateMissing));
            } else {
                page.changed();
            }
        },
        discard(draftId) {
            if (state.moveLocalDraftId === draftId) {
                state.moveLocalDraftId = "";
                state.moveDraftActive = false;
                state.moveFormOpen = false;
                state.moveDirty = false;
                state.moveDraft = {...Move.newDraft(), source: "saved"};
                moveSave.cancel();
                updateMoveControls();
            }
        }
    });
    elements.removeMove.addEventListener("click", () => void deleteMoveTask());
    elements.refreshRuns.addEventListener("click", () => void loadRuns());
    elements.exportLogs.addEventListener("click", () => exportMonitorLogs());
    elements.fullExportLogs.addEventListener("click", () => exportMonitorLogs(true));
    elements.clearLogs.addEventListener("click", () => void clearMonitorLogs());
    if (typeof Stowling.watchSync === "function") {
        syncHandle = Stowling.watchSync({
            domains: ["runtime", "scans", "config"],
            busyIntervalMs: 1200,
            idleIntervalMs: 6000,
            onChange: (changed) => {
                if (!changed) {
                    return loadRuns();
                }
                if (changed.has("config")) {
                    document.dispatchEvent(new CustomEvent("stowling:tasks-changed", {
                        detail: {source: "sync"}
                    }));
                }
                if (changed.has("runtime") || changed.has("scans")) {
                    return loadRuns({
                        runtime: changed.has("runtime"),
                        scans: changed.has("scans")
                    });
                }
                return undefined;
            },
            onError: () => {
                elements.monitorMessage.textContent = "同步失败 · 显示上次状态";
                elements.monitorMessage.classList.add("is-stale");
            }
        });
    } else {
        document.addEventListener("visibilitychange", () => {
            if (document.visibilityState === "visible" && Stowling.isConnected()) {
                void loadRuns();
            } else if (document.visibilityState === "hidden") {
                window.clearTimeout(state.monitorTimer);
                state.monitorTimer = 0;
            }
        }, window.Stowling?.pageEvents);
    }
    elements.showRunDetails.addEventListener("click", () => {
        renderRuntime();
        elements.runDetails.showModal();
    });
    elements.closeRunDetails.addEventListener("click", () => elements.runDetails.close());
    elements.runDetails.addEventListener("click", (event) => {
        if (event.target !== elements.runDetails) {
            return;
        }
        const bounds = elements.runDetails.getBoundingClientRect();
        if (event.clientX < bounds.left || event.clientX > bounds.right
                || event.clientY < bounds.top || event.clientY > bounds.bottom) {
            elements.runDetails.close();
        }
    });
    renderQueue();
    renderTaskProgress();
    renderMonitorLogs();
    syncMoveForm();
    Stowling.onConnected(async () => {
        await Promise.all([loadAll(), loadMoveResources()]);
    });
    scheduleMonitorPoll();
    // 等后续任务脚本都注册好加载回调，避免连接过快时漏掉任务入口。
    if (document.readyState !== "complete") {
        document.addEventListener("DOMContentLoaded", () => Stowling.mountPage("tasks"), {...window.Stowling?.pageEvents, once: true});
    } else {
        // During an in-place switch the shell calls mountPage after all task scripts have run.
        Stowling.onLeave?.(() => window.clearTimeout(state.monitorTimer));
    }
})();

/* === Scheme D4: Unified Fixed-Height Hero Stage Controller === */
(() => {
    "use strict";

    const pageEvents = window.Stowling?.pageEvents;
    const stage = document.getElementById("task-hero-stage");
    const editorHost = document.getElementById("hero-editor-host");
    const cardGrid = document.getElementById("task-card-grid");
    const draftStaging = document.getElementById("task-draft-staging");
    if (!stage || !editorHost || !cardGrid) return;

    const el = {
        modeMonitor: document.getElementById("hero-mode-monitor"),
        modeConfig: document.getElementById("hero-mode-config"),
        slimBar: document.getElementById("hero-slim-run-bar"),
        slimLabel: document.getElementById("hero-slim-label"),
        slimSegments: document.getElementById("hero-slim-segments"),
        slimValue: document.getElementById("hero-slim-value"),
        issuePill: document.getElementById("hero-issue-pill"),
        logPinned: document.getElementById("task-log-pinned"),
        monitorActions: document.getElementById("hero-monitor-actions"),
        configActions: document.getElementById("hero-config-actions"),
        backMonitor: document.getElementById("hero-back-monitor"),
        monitorView: document.getElementById("hero-monitor-view"),
        configView: document.getElementById("hero-config-view"),
        quickTabs: document.getElementById("hero-quick-tabs"),
        autosaveHint: document.getElementById("hero-autosave-hint"),
        statusBanner: document.getElementById("hero-status-banner"),
        draftCardsHost: document.getElementById("task-draft-cards"),
        draftFilterBtn: document.getElementById("task-filter-draft"),
        otherRecent: document.getElementById("hero-other-recent"),
        classifyRecentCount: document.getElementById("classify-recent-count"),
        classifyRecentList: document.getElementById("classify-recent-list"),
        progressLabel: document.getElementById("task-progress-label"),
        progressValue: document.getElementById("task-progress-value"),
        progressSegments: document.getElementById("task-progress-segments"),
        progressCard: document.getElementById("task-progress-meter"),
        filterGroup: document.getElementById("task-status-filters"),
        searchInput: document.getElementById("task-list-search"),
        filterEmpty: document.getElementById("task-filter-empty"),
        openCreator: document.getElementById("open-task-creator"),
        closeCreator: document.getElementById("close-task-creator"),
        creatorDialog: document.getElementById("task-creator-dialog"),
        selectionPanel: document.querySelector(".task-selection-panel"),
        heroBody: document.getElementById("hero-body")
    };

    const LIST_KIND_LABELS = {
        "move-task-list": "移动到坐标",
        "auto-task-list": "掉落物拾取",
        "auto-eat-list": "自动进食",
        "material-task-list": "自动收集材料",
        "organize-zones-list": "整理分类区",
        "refresh-cache-list": "刷新缓存",
        "craft-restock-list": "自动合成补货"
    };

    const RUN_STATE_LABELS = {
        QUEUED: "排队中",
        RUNNING: "运行中",
        WAITING: "等待中",
        INTERRUPTING: "正在停止",
        INTERRUPTION_FAILED: "停止失败",
        SUCCEEDED: "已完成",
        FAILED: "失败",
        SKIPPED: "已跳过",
        PREEMPTED: "已中断",
        CANCELLED: "已取消"
    };

    const portals = new WeakMap();
    const state = {
        active: null, // { source, button, body, card, name, taskId, isDraft, draftId }
        runs: [],
        queue: [],
        triggers: [],
        filter: "all",
        search: "",
        syncQueued: false,
        quickTabsKey: "",
        pendingNextRun: new Map(), // taskId -> savedAtMs
        cardIssues: new Map(),     // taskId -> issue object
        dismissedIssues: new Set(),
        pinnedExpandedKey: "",
        pinnedCollapsed: false,
        pinnedFlashTimer: 0,
        lastPinnedSig: ""
    };

    /** @param {HTMLElement} card @returns {string} */
    function cardTitle(card) {
        const title = card?.querySelector(".pickup-task-title");
        if (!title) return "";
        const span = title.querySelector("span");
        return String((span ? span.textContent : title.textContent) || "").trim();
    }

    /** @param {HTMLElement} card @returns {string} */
    function cardKindLabel(card) {
        if (!card) return "任务";
        if (card.dataset.taskKind === "CLASSIFICATION") return "分类";
        if (card.dataset.taskKind === "PICKUP") return "掉落物拾取";
        const list = card.parentElement;
        if (list?.id && LIST_KIND_LABELS[list.id]) return LIST_KIND_LABELS[list.id];
        const title = cardTitle(card);
        if (title.startsWith("新建 · ")) return title.slice(5).trim() || "任务";
        return "任务";
    }

    /** @param {HTMLElement} card @returns {boolean} */
    function isCardActive(card) {
        const sw = card?.querySelector(".pickup-task-header input.settings-switch");
        return Boolean(sw?.checked);
    }

    /** @returns {Array<HTMLElement>} */
    function savedCards() {
        return Array.from(cardGrid.querySelectorAll(
            ".move-task-list:not(#task-draft-cards) > article.pickup-task-module"
        ));
    }

    /** @returns {Array<HTMLElement>} */
    function draftCards() {
        return el.draftCardsHost
            ? Array.from(el.draftCardsHost.querySelectorAll(":scope > article.pickup-task-module"))
            : [];
    }

    /** @param {HTMLElement} body @returns {void} */
    function restoreBody(body) {
        const home = portals.get(body);
        if (!home) return;
        portals.delete(body);
        if (body.parentElement !== editorHost) return;
        if (home.card?.isConnected) {
            if (home.next && home.next.parentElement === home.card) {
                home.card.insertBefore(body, home.next);
            } else {
                home.card.append(body);
            }
        } else {
            body.remove();
        }
    }

    /** @param {HTMLElement} card @param {HTMLElement} body @returns {void} */
    function mountBody(card, body) {
        if (state.active?.body && state.active.body !== body) {
            restoreBody(state.active.body);
        }
        if (body.parentElement !== editorHost) {
            if (!portals.has(body)) {
                portals.set(body, { card, next: body.nextSibling });
            }
            editorHost.append(body);
        }
        body.hidden = false;
        body.inert = false;
    }

    /** @returns {void} */
    function renderStatusBanner() {
        const isConfig = stage.dataset.mode === "config" && Boolean(state.active);
        stage.classList.toggle("is-draft-stage", Boolean(isConfig && state.active?.isDraft));
        if (!el.statusBanner) return;
        if (!isConfig || !state.active) {
            el.statusBanner.hidden = true;
            if (el.autosaveHint) {
                el.autosaveHint.className = "hero-autosave-hint";
                el.autosaveHint.textContent = "修改后自动保存";
            }
            return;
        }
        if (state.active.isDraft) {
            const draftId = state.active.draftId || "";
            const stashed = draftId ? window.StowlingTaskDrafts?.get(draftId) : null;
            el.statusBanner.hidden = false;
            el.statusBanner.className = "hero-status-banner is-draft";
            const copy = document.createElement("div");
            copy.className = "hero-banner-copy";
            const pill = document.createElement("span");
            pill.className = "hero-banner-pill";
            pill.textContent = stashed ? "草稿已暂存" : "新建草稿";
            const text = document.createElement("span");
            text.textContent = stashed
                ? (stashed.missingText
                    ? `${stashed.missingText} · 切换任务或离开页面不会丢失已填内容，补齐后自动保存为正式任务。`
                    : "当前草稿已自动暂存，切换任务或离开页面不会丢失，补齐必选项后自动保存为正式任务。")
                : "填写任意设置后自动暂存为草稿，切换页面不会丢失；补齐必选项后自动保存为正式任务。";
            copy.append(pill, text);
            const actions = document.createElement("div");
            actions.className = "hero-banner-actions";
            const discardBtn = document.createElement("button");
            discardBtn.type = "button";
            discardBtn.className = "hero-banner-btn is-danger";
            discardBtn.textContent = "放弃草稿";
            discardBtn.addEventListener("click", () => {
                if (draftId) {
                    window.StowlingTaskDrafts?.discard(draftId);
                }
                closeActiveTask();
            });
            actions.append(discardBtn);
            el.statusBanner.replaceChildren(copy, actions);
            if (el.autosaveHint) {
                el.autosaveHint.className = "hero-autosave-hint is-draft";
                el.autosaveHint.textContent = stashed ? "已自动暂存为草稿" : "未完成自动暂存";
            }
            return;
        }
        const running = isCardActive(state.active.card);
        const taskId = state.active.taskId || "";
        if (!running && taskId) {
            state.pendingNextRun.delete(taskId);
        }
        if (running) {
            const pending = Boolean(taskId && state.pendingNextRun.has(taskId));
            el.statusBanner.hidden = false;
            el.statusBanner.className = pending
                ? "hero-status-banner is-running-pending"
                : "hero-status-banner is-running-edit";
            const copy = document.createElement("div");
            copy.className = "hero-banner-copy";
            const pill = document.createElement("span");
            pill.className = "hero-banner-pill";
            pill.textContent = pending ? "已修改 · 下次任务生效" : "运行中可编辑";
            const text = document.createElement("span");
            text.textContent = pending
                ? "你对运行中任务的改动已自动保存，本轮仍按原配置继续执行，下一次任务启动时生效。"
                : "当前任务正在运行或监听中，可直接调整选项并自动保存，改动将在下一次任务启动时生效（不影响本轮）。";
            copy.append(pill, text);
            el.statusBanner.replaceChildren(copy);
            if (el.autosaveHint) {
                el.autosaveHint.className = pending
                    ? "hero-autosave-hint is-next-run"
                    : "hero-autosave-hint";
                el.autosaveHint.textContent = pending
                    ? "已保存 · 下次任务生效"
                    : "运行中修改自动保存（下次生效）";
            }
            return;
        }
        el.statusBanner.hidden = true;
        if (el.autosaveHint) {
            el.autosaveHint.className = "hero-autosave-hint";
            el.autosaveHint.textContent = "修改后自动保存";
        }
    }

    /** @param {string} mode @param {{resetScroll?: boolean}} [options] @returns {void} */
    function setStageMode(mode, options = {}) {
        const isConfig = mode === "config" && Boolean(state.active);
        stage.dataset.mode = isConfig ? "config" : "monitor";
        if (el.monitorView) el.monitorView.hidden = isConfig;
        if (el.configView) el.configView.hidden = !isConfig;
        if (el.monitorActions) el.monitorActions.hidden = isConfig;
        if (el.configActions) el.configActions.hidden = !isConfig;
        if (el.slimBar) el.slimBar.hidden = !isConfig;
        if (el.modeMonitor) {
            el.modeMonitor.classList.toggle("is-active", !isConfig);
            el.modeMonitor.setAttribute("aria-selected", String(!isConfig));
        }
        if (el.modeConfig) {
            el.modeConfig.hidden = !isConfig;
            el.modeConfig.classList.toggle("is-active", isConfig);
            el.modeConfig.setAttribute("aria-selected", String(isConfig));
            if (isConfig) {
                const name = cardTitle(state.active.card) || state.active.name || "任务";
                const nextTitle = `任务配置 · ${name}`;
                if (el.modeConfig.textContent !== nextTitle) el.modeConfig.textContent = nextTitle;
            }
        }
        if (isConfig && options.resetScroll && el.heroBody) {
            el.heroBody.scrollTop = 0;
        }
        renderStatusBanner();
        syncEditingCardHighlight();
        renderQuickTabs();
        renderRecentRecords();
        syncIssuePill();
    }

    /** @returns {void} */
    function syncEditingCardHighlight() {
        const activeCard = state.active?.card || null;
        const activeDraftId = state.active?.isDraft ? (state.active.draftId || "") : "";
        for (const card of savedCards()) {
            const editing = card === activeCard && stage.dataset.mode === "config";
            card.classList.toggle("is-stage-editing", editing);
            const hint = card.querySelector(".task-card-d4-hint");
            const taskId = card.dataset.taskId || "";
            const issue = taskId ? state.cardIssues.get(taskId) : null;
            if (hint) {
                const showIssueLink = Boolean(issue && !editing);
                const nextHint = editing ? "正在配置" : showIssueLink ? "查看置顶 ↑" : "点击配置";
                if (hint.textContent !== nextHint) hint.textContent = nextHint;
                hint.classList.toggle("is-issue-link", showIssueLink);
                if (showIssueLink && issue) hint.dataset.issueKey = issue.key;
                else delete hint.dataset.issueKey;
            }
        }
        for (const card of draftCards()) {
            const editing = Boolean(activeDraftId && card.dataset.draftId === activeDraftId
                && stage.dataset.mode === "config");
            card.classList.toggle("is-stage-editing", editing);
            const hint = card.querySelector(".task-card-d4-hint");
            const nextHint = editing ? "正在补全" : "继续补全";
            if (hint && hint.textContent !== nextHint) hint.textContent = nextHint;
        }
    }

    /** @returns {void} */
    function renderQuickTabs() {
        if (!el.quickTabs) return;
        const cards = savedCards();
        const drafts = window.StowlingTaskDrafts?.list?.() || [];
        const activeDraftId = state.active?.isDraft ? (state.active.draftId || "") : "";
        const nextKey = [
            ...drafts.map(d => `D:${d.id}:${d.name}:${d.id === activeDraftId ? 1 : 0}`),
            ...cards.map(c => `S:${c.dataset.taskId || ""}:${cardTitle(c)}:${state.active?.card === c ? 1 : 0}`)
        ].join("|");
        if (state.quickTabsKey === nextKey) return;
        state.quickTabsKey = nextKey;
        el.quickTabs.replaceChildren();
        if (cards.length === 0 && drafts.length === 0) return;
        const label = document.createElement("span");
        label.className = "hero-cfg-tabs-label";
        label.textContent = "快速切换：";
        el.quickTabs.append(label);
        for (const draft of drafts) {
            const btn = document.createElement("button");
            btn.type = "button";
            btn.className = "hero-cfg-tab is-draft";
            if (draft.id === activeDraftId) btn.classList.add("is-active");
            btn.textContent = draft.name || `草稿 · ${draft.kindLabel || "任务"}`;
            btn.addEventListener("click", () => {
                if (draft.id === activeDraftId) return;
                window.StowlingTaskDrafts?.open(draft.id);
            });
            el.quickTabs.append(btn);
        }
        for (const card of cards) {
            const name = cardTitle(card) || "未命名任务";
            const btn = document.createElement("button");
            btn.type = "button";
            btn.className = "hero-cfg-tab";
            if (state.active?.card === card) btn.classList.add("is-active");
            btn.textContent = name;
            btn.addEventListener("click", () => {
                if (state.active?.card === card) return;
                const expand = card.querySelector(".pickup-task-expand");
                if (expand && !expand.disabled) expand.click();
            });
            el.quickTabs.append(btn);
        }
    }

    /** @returns {void} */
    function syncSlimRunBar() {
        if (!el.slimBar || !el.progressLabel || !el.progressValue || !el.progressSegments) return;
        const labelText = String(el.progressLabel.textContent || "").trim() || "暂无运行任务";
        const valueText = String(el.progressValue.textContent || "").trim() || "空闲";
        const meterState = el.progressSegments.dataset.state || "idle";
        const idle = meterState === "idle" || labelText === "暂无运行任务";
        el.slimBar.classList.toggle("is-idle", idle);
        if (el.progressCard && el.progressCard.classList.contains("is-idle") !== idle) {
            el.progressCard.classList.toggle("is-idle", idle);
        }
        if (el.slimLabel) {
            el.slimLabel.textContent = idle ? "当前空闲" : labelText;
        }
        if (el.slimValue) {
            el.slimValue.textContent = valueText;
        }
        if (el.slimSegments) {
            el.slimSegments.dataset.state = meterState;
            const srcSegs = Array.from(el.progressSegments.children);
            const dstSegs = Array.from(el.slimSegments.children);
            dstSegs.forEach((seg, idx) => {
                seg.classList.toggle("is-filled", Boolean(srcSegs[idx]?.classList.contains("is-filled")));
            });
        }
    }

    /** @param {string} iso @returns {string} */
    function formatShortTime(iso) {
        const ms = Date.parse(String(iso || ""));
        if (!Number.isFinite(ms)) return "--:--";
        return new Date(ms).toLocaleTimeString("zh-CN", { hour: "2-digit", minute: "2-digit", hour12: false });
    }

    /** @param {object} run @returns {string} */
    function runTone(run) {
        const st = run?.state;
        if (st === "FAILED" || st === "INTERRUPTION_FAILED") return "danger";
        if (st === "QUEUED" || st === "WAITING" || st === "INTERRUPTING") return "warn";
        if (st === "RUNNING" || st === "SUCCEEDED") return "ok";
        return "muted";
    }

    /** @param {object} run @returns {string} */
    function runSummaryText(run) {
        const label = RUN_STATE_LABELS[run?.state] || String(run?.state || "");
        const msg = String(run?.message || "")
            .replace(/^第 [\d.]+ 步（[^）]+）执行失败[:：]\s*/, "")
            .trim();
        return msg ? `${label} · ${msg}` : label;
    }

    /** @returns {Array<object>} */
    function activeTaskRuns() {
        if (!state.active || state.active.isDraft) return [];
        const taskId = String(state.active.taskId || "").trim();
        const taskName = cardTitle(state.active.card) || state.active.name || "";
        const combined = [...state.queue, ...state.runs];
        const seen = new Set();
        const matched = [];
        for (const run of combined) {
            if (!run) continue;
            const key = String(run.runId || `${run.taskId}:${run.startedAt || run.updatedAt || ""}`);
            if (seen.has(key)) continue;
            const sameId = taskId && String(run.taskId || "") === taskId;
            const sameName = taskName && String(run.taskName || "").trim() === taskName;
            if (!sameId && !sameName) continue;
            seen.add(key);
            matched.push(run);
        }
        matched.sort((a, b) => {
            const ta = Date.parse(String(a.updatedAt || a.startedAt || "")) || 0;
            const tb = Date.parse(String(b.updatedAt || b.startedAt || "")) || 0;
            return tb - ta;
        });
        return matched.slice(0, 3);
    }

    /** @param {HTMLElement} listEl @param {Array<object>} records @returns {void} */
    function fillRecentList(listEl, records) {
        listEl.replaceChildren();
        if (!records.length) {
            const empty = document.createElement("p");
            empty.className = "task-recent-empty";
            empty.textContent = "暂无最近运行记录";
            listEl.append(empty);
            return;
        }
        for (const run of records) {
            const row = document.createElement("div");
            row.className = "task-recent-row";
            const dot = document.createElement("span");
            dot.className = `task-recent-dot is-${runTone(run)}`;
            dot.setAttribute("aria-hidden", "true");
            const time = document.createElement("time");
            time.className = "task-recent-time";
            time.textContent = formatShortTime(run.updatedAt || run.startedAt);
            const text = document.createElement("span");
            text.className = "task-recent-msg";
            const summary = runSummaryText(run);
            text.textContent = summary;
            text.title = summary;
            row.append(dot, time, text);
            listEl.append(row);
        }
    }

    /** @param {HTMLElement | null} container @returns {HTMLElement | null} */
    function findVisibleRecentHost(container) {
        if (!container?.querySelectorAll) return null;
        for (const host of container.querySelectorAll("[data-task-recent-host]")) {
            if (host.hidden || host.closest("[hidden]")) continue;
            return host;
        }
        return null;
    }

    /** @returns {void} */
    function renderRecentRecords() {
        if (!state.active || stage.dataset.mode !== "config") {
            if (el.otherRecent) el.otherRecent.hidden = true;
            return;
        }
        const records = activeTaskRuns();
        const inlineHost = findVisibleRecentHost(state.active.body);
        if (inlineHost) {
            const countEl = inlineHost.querySelector("[data-task-recent-count]");
            const listEl = inlineHost.querySelector("[data-task-recent-list]");
            if (countEl) countEl.textContent = `${records.length} 条`;
            if (listEl) fillRecentList(listEl, records);
            if (el.otherRecent) el.otherRecent.hidden = true;
            return;
        }
        const classifyVisible = Boolean(
            state.active.body?.querySelector("#classify-flow-section:not([hidden])")
        );
        if (classifyVisible && el.classifyRecentList && el.classifyRecentCount) {
            el.classifyRecentCount.textContent = `${records.length} 条`;
            fillRecentList(el.classifyRecentList, records);
            if (el.otherRecent) el.otherRecent.hidden = true;
            return;
        }
        if (!el.otherRecent) return;
        if (state.active.isDraft) {
            el.otherRecent.hidden = true;
            return;
        }
        el.otherRecent.hidden = false;
        el.otherRecent.replaceChildren();
        const head = document.createElement("div");
        head.className = "task-recent-head";
        const title = document.createElement("span");
        title.textContent = "本任务最近记录";
        const count = document.createElement("span");
        count.className = "task-recent-count";
        count.textContent = `${records.length} 条`;
        head.append(title, count);
        const list = document.createElement("div");
        list.className = "task-recent-list";
        fillRecentList(list, records);
        el.otherRecent.append(head, list);
    }

    /** @returns {void} */
    function renderDraftCards() {
        if (!el.draftCardsHost) return;
        const drafts = window.StowlingTaskDrafts?.list?.() || [];
        if (el.draftFilterBtn) {
            el.draftFilterBtn.hidden = drafts.length === 0 && state.filter !== "draft";
            el.draftFilterBtn.textContent = drafts.length ? `草稿 (${drafts.length})` : "草稿";
        }
        if (drafts.length === 0 && state.filter === "draft") {
            state.filter = "all";
            for (const pill of el.filterGroup?.querySelectorAll("[data-task-filter]") || []) {
                pill.setAttribute("aria-pressed", String(pill.dataset.taskFilter === "all"));
            }
        }
        const nodes = [];
        for (const draft of drafts) {
            const card = document.createElement("article");
            card.className = "pickup-task-module is-draft-card";
            card.dataset.draftId = draft.id;
            const header = document.createElement("div");
            header.className = "pickup-task-header";
            const title = document.createElement("h3");
            title.className = "pickup-task-title";
            const titleText = document.createElement("span");
            titleText.textContent = draft.name || `草稿 · ${draft.kindLabel || "任务"}`;
            const badge = document.createElement("span");
            badge.className = "task-card-badge is-draft";
            badge.textContent = "草稿";
            title.append(titleText, badge);
            const expandBtn = document.createElement("button");
            expandBtn.type = "button";
            expandBtn.className = "pickup-task-expand";
            expandBtn.setAttribute("aria-label", `继续编辑${draft.name || "草稿"}`);
            expandBtn.textContent = "›";
            expandBtn.addEventListener("click", () => {
                window.StowlingTaskDrafts?.open(draft.id);
            });
            const swWrap = document.createElement("span");
            swWrap.className = "task-draft-switch-wrap";
            const sw = document.createElement("input");
            sw.type = "checkbox";
            sw.role = "switch";
            sw.className = "settings-switch";
            sw.disabled = true;
            sw.setAttribute("aria-label", `${draft.name || "草稿"}，补齐必选项后可启动`);
            const blocker = document.createElement("button");
            blocker.type = "button";
            blocker.className = "task-draft-switch-blocker";
            blocker.title = "补齐必选项后可启动，点击查看待填项";
            blocker.setAttribute("aria-label", "查看草稿待填项");
            blocker.addEventListener("click", () => {
                window.StowlingTaskDrafts?.open(draft.id, {locateMissing: true});
            });
            swWrap.append(sw, blocker);
            header.append(title, expandBtn, swWrap);
            const desc = document.createElement("p");
            desc.className = "task-card-draft-desc";
            desc.textContent = draft.missingText || "尚有必选项未填 · 补齐后自动转正";
            const foot = document.createElement("div");
            foot.className = "task-card-d4-foot";
            const left = document.createElement("span");
            left.className = "task-card-d4-meta";
            const dot = document.createElement("i");
            dot.className = "task-card-d4-dot";
            dot.setAttribute("aria-hidden", "true");
            const kindSpan = document.createElement("span");
            kindSpan.className = "task-card-d4-kind";
            kindSpan.textContent = `${draft.kindLabel || "任务"} · 暂存草稿`;
            left.append(dot, kindSpan);
            const hint = document.createElement("span");
            hint.className = "task-card-d4-hint";
            hint.textContent = "继续补全";
            foot.append(left, hint);
            card.append(header, desc, foot);
            card.addEventListener("click", (ev) => {
                if (ev.target instanceof Element && ev.target.closest("button, input")) return;
                window.StowlingTaskDrafts?.open(draft.id);
            });
            nodes.push(card);
        }
        el.draftCardsHost.replaceChildren(...nodes);
    }

    /** @param {string} raw @returns {string} */
    function cleanIssueSummary(raw) {
        return String(raw || "")
            .replace(/^第 [\d.]+ 步（[^）]+）执行失败[:：]\s*/, "")
            .replace(/\s+/g, " ")
            .trim();
    }

    /** @param {string} taskId @returns {object | null} */
    function latestRunForTaskId(taskId) {
        if (!taskId) return null;
        let best = null;
        let bestMs = -Infinity;
        for (const run of state.runs) {
            if (!run || String(run.taskId || "") !== taskId) continue;
            const ms = Date.parse(String(run.updatedAt || run.startedAt || "")) || 0;
            if (!best || ms >= bestMs) {
                best = run;
                bestMs = ms;
            }
        }
        return best;
    }

    /** @param {Array<HTMLElement>} cards @returns {Array<object>} */
    function collectTaskIssues(cards) {
        const rawIssues = [];
        const seenTaskIds = new Set();

        for (const card of cards) {
            const taskId = card.dataset.taskId || "";
            if (!taskId) continue;
            const taskName = cardTitle(card) || cardKindLabel(card);
            const isCraftRestock = card.parentElement?.id === "craft-restock-list";

            if (isCraftRestock) {
                const noticeEl = card.querySelector(":scope > .refresh-task-timing:not([hidden])");
                const noticeText = cleanIssueSummary(noticeEl?.textContent || "");
                if (noticeText) {
                    rawIssues.push({
                        key: `notice:${taskId}:${noticeText}`,
                        taskId,
                        card,
                        taskName,
                        level: "warn",
                        badge: "配置未完成",
                        cardShort: "配置未完成",
                        summary: noticeText,
                        hasDetail: false
                    });
                    seenTaskIds.add(taskId);
                    continue;
                }
                const craftRes = card.querySelector(":scope > .craft-restock-result:not([hidden])");
                const tone = craftRes?.dataset?.tone || "";
                if (craftRes && (tone === "warning" || tone === "error")) {
                    const badges = Array.from(craftRes.querySelectorAll(".craft-restock-result-badge"))
                        .map((node) => String(node.textContent || "").trim())
                        .filter(Boolean);
                    const badge = badges[0] || (tone === "error" ? "补货失败" : "需处理");
                    const summary = cleanIssueSummary(
                        craftRes.querySelector(".craft-restock-result-summary")?.textContent || ""
                    ) || (tone === "error" ? "上轮补货出现异常" : "上轮补货存在跳过项");
                    const hasDetail = Boolean(window.StowlingCraftRestockDetails?.hasDetails?.(taskId));
                    rawIssues.push({
                        key: `craft:${taskId}:${tone}:${badge}:${summary}`,
                        taskId,
                        card,
                        taskName,
                        level: tone === "error" ? "error" : "warn",
                        badge,
                        cardShort: badge,
                        summary,
                        hasDetail
                    });
                    seenTaskIds.add(taskId);
                    continue;
                }
            }

            const lastRun = latestRunForTaskId(taskId);
            if (lastRun && (lastRun.state === "FAILED" || lastRun.state === "INTERRUPTION_FAILED")) {
                const badge = lastRun.state === "INTERRUPTION_FAILED" ? "收尾失败" : "执行失败";
                const summary = cleanIssueSummary(lastRun.message) || "最近一次运行失败";
                rawIssues.push({
                    key: `run:${taskId}:${lastRun.runId || lastRun.updatedAt || lastRun.startedAt || summary}`,
                    taskId,
                    card,
                    taskName,
                    level: "error",
                    badge,
                    cardShort: badge,
                    summary,
                    hasDetail: false
                });
                seenTaskIds.add(taskId);
                continue;
            }

            const errTrigger = state.triggers.find(
                (t) => t && String(t.targetTaskId || "") === taskId && t.state === "ERROR"
            );
            if (errTrigger) {
                const summary = cleanIssueSummary(errTrigger.message) || "任务监听触发异常";
                rawIssues.push({
                    key: `trigger:${taskId}:${summary}`,
                    taskId,
                    card,
                    taskName,
                    level: "error",
                    badge: "监听异常",
                    cardShort: "监听异常",
                    summary,
                    hasDetail: false
                });
                seenTaskIds.add(taskId);
            }
        }

        // Prune dismissed keys that no longer exist so future recurrences reappear
        const currentKeys = new Set(rawIssues.map((item) => item.key));
        for (const dismissedKey of [...state.dismissedIssues]) {
            if (!currentKeys.has(dismissedKey)) state.dismissedIssues.delete(dismissedKey);
        }

        const active = rawIssues
            .filter((item) => !state.dismissedIssues.has(item.key))
            .sort((a, b) => (a.level === "error" ? 0 : 1) - (b.level === "error" ? 0 : 1));

        state.cardIssues.clear();
        for (const item of active) state.cardIssues.set(item.taskId, item);
        return active;
    }

    /** @returns {void} */
    function syncIssuePill() {
        if (!el.issuePill) return;
        const count = state.cardIssues.size;
        const show = stage.dataset.mode === "config" && count > 0;
        el.issuePill.hidden = !show;
        if (!show) return;
        const hasError = Array.from(state.cardIssues.values()).some((item) => item.level === "error");
        el.issuePill.classList.toggle("is-error", hasError);
        const label = `${count} 个任务异常 · 返回查看`;
        if (el.issuePill.dataset.label !== label) {
            el.issuePill.dataset.label = label;
            el.issuePill.replaceChildren();
            const dot = document.createElement("span");
            dot.className = "hero-issue-pill-dot";
            dot.setAttribute("aria-hidden", "true");
            const text = document.createElement("span");
            text.textContent = label;
            el.issuePill.append(dot, text);
        }
    }

    /** @param {HTMLElement | null} card @returns {void} */
    function openCardConfig(card) {
        if (!card) return;
        const expand = card.querySelector(".pickup-task-expand");
        if (expand && !expand.disabled) expand.click();
    }

    /** @param {string} [issueKey] @returns {void} */
    function focusPinnedIssue(issueKey = "") {
        if (stage.dataset.mode === "config") closeActiveTask();
        state.pinnedCollapsed = false;
        if (issueKey) {
            const matched = Array.from(state.cardIssues.values()).find((item) => item.key === issueKey);
            if (matched?.hasDetail) state.pinnedExpandedKey = matched.key;
        }
        state.lastPinnedSig = "";
        runSyncedEnhance();
        const pinnedCard = el.logPinned?.querySelector(".log-pinned-card");
        if (pinnedCard) {
            pinnedCard.classList.add("is-flash");
            clearTimeout(state.pinnedFlashTimer);
            state.pinnedFlashTimer = setTimeout(() => {
                pinnedCard.classList.remove("is-flash");
            }, 720);
        }
        stage.scrollIntoView?.({ behavior: "smooth", block: "nearest" });
    }

    /** @param {object} item @param {boolean} singleMode @returns {HTMLElement} */
    function buildPinnedRow(item, singleMode) {
        const row = document.createElement("div");
        row.className = singleMode ? "log-pinned-single" : "log-pinned-subrow";

        const main = document.createElement("div");
        main.className = "log-pinned-main";
        if (singleMode) {
            const tag = document.createElement("span");
            tag.className = item.level === "error" ? "log-pin-tag is-error" : "log-pin-tag";
            tag.textContent = "置顶异常";
            main.append(tag);
        }
        const taskSpan = document.createElement("span");
        taskSpan.className = "log-pinned-task";
        taskSpan.textContent = item.taskName;
        const badgeSpan = document.createElement("span");
        badgeSpan.className = item.level === "error" ? "log-pinned-badge is-error" : "log-pinned-badge";
        badgeSpan.textContent = item.badge;
        const summarySpan = document.createElement("span");
        summarySpan.className = "log-pinned-summary";
        summarySpan.textContent = item.summary;
        main.append(taskSpan, badgeSpan, summarySpan);

        const actions = document.createElement("div");
        actions.className = "log-pinned-actions";

        if (item.hasDetail) {
            const isOpen = state.pinnedExpandedKey === item.key;
            const detailBtn = document.createElement("button");
            detailBtn.type = "button";
            detailBtn.className = isOpen ? "log-pin-btn is-open" : "log-pin-btn";
            detailBtn.setAttribute("aria-expanded", String(isOpen));
            detailBtn.textContent = isOpen ? "收起明细 ▴" : "查看明细 ▾";
            detailBtn.addEventListener("click", () => {
                state.pinnedExpandedKey = isOpen ? "" : item.key;
                state.lastPinnedSig = "";
                runSyncedEnhance();
            });
            actions.append(detailBtn);
        }

        const configBtn = document.createElement("button");
        configBtn.type = "button";
        configBtn.className = "log-pin-btn";
        configBtn.textContent = "去配置";
        configBtn.addEventListener("click", () => openCardConfig(item.card));
        actions.append(configBtn);

        const dismissBtn = document.createElement("button");
        dismissBtn.type = "button";
        dismissBtn.className = "log-pin-dismiss";
        dismissBtn.title = "忽略本次提醒";
        dismissBtn.setAttribute("aria-label", `忽略 ${item.taskName} 提醒`);
        dismissBtn.textContent = "✕";
        dismissBtn.addEventListener("click", () => {
            state.dismissedIssues.add(item.key);
            if (state.pinnedExpandedKey === item.key) state.pinnedExpandedKey = "";
            state.lastPinnedSig = "";
            runSyncedEnhance();
        });
        actions.append(dismissBtn);

        row.append(main, actions);
        return row;
    }

    /** @param {Array<object>} issues @returns {void} */
    function renderPinnedIssues(issues) {
        syncIssuePill();
        if (!el.logPinned) return;
        if (!issues.length) {
            state.pinnedExpandedKey = "";
            state.lastPinnedSig = "";
            el.logPinned.hidden = true;
            el.logPinned.replaceChildren();
            return;
        }
        const openDetailItem = issues.find((item) => item.key === state.pinnedExpandedKey && item.hasDetail) || null;
        if (!openDetailItem) state.pinnedExpandedKey = "";

        const sig = JSON.stringify({
            collapsed: state.pinnedCollapsed,
            expanded: state.pinnedExpandedKey,
            items: issues.map((i) => [i.key, i.level, i.badge, i.summary, i.hasDetail])
        });
        el.logPinned.hidden = false;
        if (sig === state.lastPinnedSig && el.logPinned.childElementCount > 0) return;
        state.lastPinnedSig = sig;

        const hasError = issues.some((item) => item.level === "error");
        const card = document.createElement("div");
        card.className = hasError ? "log-pinned-card has-error" : "log-pinned-card";

        if (issues.length === 1) {
            card.append(buildPinnedRow(issues[0], true));
        } else {
            const head = document.createElement("div");
            head.className = state.pinnedCollapsed ? "log-pinned-head is-collapsed" : "log-pinned-head";
            const headLeft = document.createElement("div");
            headLeft.className = "log-pinned-head-left";
            const tag = document.createElement("span");
            tag.className = hasError ? "log-pin-tag is-error" : "log-pin-tag";
            tag.textContent = "置顶异常";
            const title = document.createElement("span");
            title.textContent = `当前有 ${issues.length} 个任务需要处理`;
            headLeft.append(tag, title);

            const headActions = document.createElement("div");
            headActions.className = "log-pinned-actions";
            const toggleBtn = document.createElement("button");
            toggleBtn.type = "button";
            toggleBtn.className = "log-pin-btn";
            toggleBtn.textContent = state.pinnedCollapsed ? "展开列表 ▾" : "收起 ▴";
            toggleBtn.addEventListener("click", () => {
                state.pinnedCollapsed = !state.pinnedCollapsed;
                if (state.pinnedCollapsed) state.pinnedExpandedKey = "";
                state.lastPinnedSig = "";
                runSyncedEnhance();
            });
            const dismissAll = document.createElement("button");
            dismissAll.type = "button";
            dismissAll.className = "log-pin-dismiss";
            dismissAll.textContent = "全部忽略";
            dismissAll.addEventListener("click", () => {
                for (const item of issues) state.dismissedIssues.add(item.key);
                state.pinnedExpandedKey = "";
                state.lastPinnedSig = "";
                runSyncedEnhance();
            });
            headActions.append(toggleBtn, dismissAll);
            head.append(headLeft, headActions);
            card.append(head);

            if (!state.pinnedCollapsed) {
                const rowsHost = document.createElement("div");
                rowsHost.className = "log-pinned-rows";
                for (const item of issues) rowsHost.append(buildPinnedRow(item, false));
                card.append(rowsHost);
            }
        }

        if (openDetailItem && !state.pinnedCollapsed) {
            const detailBox = document.createElement("div");
            detailBox.className = "log-pinned-detail";
            const rendered = window.StowlingCraftRestockDetails?.render?.(openDetailItem.taskId, detailBox);
            if (rendered) card.append(detailBox);
        }

        el.logPinned.replaceChildren(card);
    }

    /** @returns {void} */
    function enhanceCardsAndFilter() {
        const cards = savedCards();
        const drafts = draftCards();
        const activeIssues = collectTaskIssues(cards);
        let shownCount = 0;
        const query = state.search.toLowerCase();

        for (const card of drafts) {
            const titleText = cardTitle(card);
            const descText = String(card.querySelector(".task-card-draft-desc")?.textContent || "");
            if (descText && card.title !== descText) card.title = descText;
            let visible = state.filter === "all" || state.filter === "draft";
            if (visible && query) {
                const hay = `${titleText} ${descText} 草稿`.toLowerCase();
                if (!hay.includes(query)) visible = false;
            }
            card.classList.toggle("is-filtered-out", !visible);
            if (visible) shownCount += 1;
        }

        for (const card of cards) {
            const active = isCardActive(card);
            const taskId = card.dataset.taskId || "";
            if (!active && taskId) state.pendingNextRun.delete(taskId);
            const pendingNext = Boolean(active && taskId && state.pendingNextRun.has(taskId));
            const issue = taskId ? state.cardIssues.get(taskId) : null;
            const kindLabel = cardKindLabel(card);
            const titleText = cardTitle(card);
            const resultEl = card.querySelector(":scope > .move-task-result");
            const timingEl = card.querySelector(":scope > .refresh-task-timing");
            const summaryText = String(
                timingEl?.textContent || resultEl?.textContent || ""
            ).trim();

            card.classList.toggle("is-card-active", active);
            card.classList.toggle("is-card-warn", Boolean(issue && issue.level === "warn"));
            card.classList.toggle("is-card-error", Boolean(issue && issue.level === "error"));
            const titleEl = card.querySelector(".pickup-task-title");
            if (titleEl) {
                let nextBadge = titleEl.querySelector(".task-card-badge.is-next-run");
                if (pendingNext && !nextBadge) {
                    nextBadge = document.createElement("span");
                    nextBadge.className = "task-card-badge is-next-run";
                    nextBadge.textContent = "下次生效";
                    titleEl.append(nextBadge);
                } else if (!pendingNext && nextBadge) {
                    nextBadge.remove();
                }
            }
            let foot = card.querySelector(":scope > .task-card-d4-foot");
            if (!foot) {
                foot = document.createElement("div");
                foot.className = "task-card-d4-foot";
                const left = document.createElement("span");
                left.className = "task-card-d4-meta";
                const dot = document.createElement("i");
                dot.className = "task-card-d4-dot";
                dot.setAttribute("aria-hidden", "true");
                const label = document.createElement("span");
                label.className = "task-card-d4-kind";
                left.append(dot, label);
                const hint = document.createElement("span");
                hint.className = "task-card-d4-hint";
                foot.append(left, hint);
                card.append(foot);
            }
            const kindNode = foot.querySelector(".task-card-d4-kind");
            const stateLabel = active ? (card.dataset.taskKind === "CLASSIFICATION" ? "运行中" : "已开启") : "空闲";
            const metaText = issue ? `${kindLabel} · ${issue.cardShort}` : `${kindLabel} · ${stateLabel}`;
            if (kindNode && kindNode.textContent !== metaText) kindNode.textContent = metaText;
            const hintNode = foot.querySelector(".task-card-d4-hint");
            const editing = state.active?.card === card && stage.dataset.mode === "config";
            const showIssueLink = Boolean(issue && !editing);
            const nextHint = editing ? "正在配置" : showIssueLink ? "查看置顶 ↑" : "点击配置";
            if (hintNode) {
                if (hintNode.textContent !== nextHint) hintNode.textContent = nextHint;
                hintNode.classList.toggle("is-issue-link", showIssueLink);
                if (showIssueLink && issue) hintNode.dataset.issueKey = issue.key;
                else delete hintNode.dataset.issueKey;
            }

            let visible = true;
            if (state.filter === "active" && !active) visible = false;
            if (state.filter === "idle" && active) visible = false;
            if (state.filter === "draft") visible = false;
            if (visible && query) {
                const hay = `${titleText} ${kindLabel} ${summaryText} ${issue?.badge || ""}`.toLowerCase();
                if (!hay.includes(query)) visible = false;
            }
            card.classList.toggle("is-filtered-out", !visible);
            if (visible) shownCount += 1;
        }

        renderPinnedIssues(activeIssues);

        if (el.filterEmpty) {
            const hasAny = cards.length + drafts.length > 0;
            const filtering = state.filter !== "all" || Boolean(query);
            el.filterEmpty.hidden = !(hasAny && filtering && shownCount === 0);
        }

        // Sync "+ 新建任务" button visibility & disabled state with underlying #new-* buttons
        if (el.openCreator && el.selectionPanel) {
            const newButtons = Array.from(el.selectionPanel.querySelectorAll(".move-task-option"));
            const anyVisible = newButtons.some((btn) => !btn.hidden);
            const anyEnabled = newButtons.some((btn) => !btn.hidden && !btn.disabled);
            el.openCreator.hidden = !anyVisible;
            el.openCreator.disabled = !anyEnabled;
        }

        // If active saved card was removed (e.g. deleted), return cleanly to monitor mode
        if (state.active && !state.active.card?.isConnected) {
            if (state.active.body) restoreBody(state.active.body);
            state.active = null;
            setStageMode("monitor");
        } else if (stage.dataset.mode === "config") {
            renderStatusBanner();
            syncEditingCardHighlight();
            renderQuickTabs();
            renderRecentRecords();
        }
    }

    let progressObserver = null;
    let cardGridObserver = null;
    let selectionObserver = null;

    /** @returns {void} */
    function runSyncedEnhance() {
        enhanceCardsAndFilter();
        cardGridObserver?.takeRecords();
    }

    /** @returns {void} */
    function scheduleSync() {
        if (state.syncQueued) return;
        state.syncQueued = true;
        queueMicrotask(() => {
            state.syncQueued = false;
            runSyncedEnhance();
        });
    }

    /** @returns {void} */
    function closeActiveTask() {
        if (!state.active) {
            setStageMode("monitor");
            return;
        }
        const { button, body } = state.active;
        if (button?.isConnected && button.getAttribute("aria-expanded") === "true" && !button.disabled) {
            button.click();
            return;
        }
        if (body) restoreBody(body);
        state.active = null;
        setStageMode("monitor");
    }

    // Listen for any task card or draft disclosing via shared StowlingTaskEditor
    document.addEventListener("stowling:task-disclose", (event) => {
        const detail = event.detail;
        if (!detail?.body || !detail?.button) return;
        const { source, button, body, open, name } = detail;
        const card = button.closest("article.pickup-task-module");
        const isDraft = Boolean(card && draftStaging?.contains(card));

        if (open) {
            if (!card) return;
            const sameSession = stage.dataset.mode === "config"
                && state.active?.body === body
                && state.active?.card === card;
            mountBody(card, body);
            state.active = {
                source,
                button,
                body,
                card,
                name: name || cardTitle(card),
                taskId: card.dataset.taskId || "",
                isDraft,
                draftId: detail.draftId || ""
            };
            setStageMode("config", {resetScroll: !sameSession});
            return;
        }

        if (state.active?.body === body) {
            restoreBody(body);
            state.active = null;
            setStageMode("monitor");
        } else if (portals.has(body)) {
            restoreBody(body);
        }
    }, pageEvents);

    // Receive live runs from tasks.js for "本任务最近记录" & pinned log anomalies
    document.addEventListener("stowling:task-runs-updated", (event) => {
        state.runs = Array.isArray(event.detail?.runs) ? event.detail.runs : [];
        state.queue = Array.isArray(event.detail?.queue) ? event.detail.queue : [];
        state.triggers = Array.isArray(event.detail?.triggers) ? event.detail.triggers : [];
        // Clear pending-next-run badge once a newer run finishes after the edit was saved.
        for (const [taskId, savedAt] of [...state.pendingNextRun.entries()]) {
            const finishedAfter = state.runs.some(run =>
                String(run?.taskId || "") === taskId
                && ["SUCCEEDED", "FAILED", "CANCELLED", "SKIPPED"].includes(run?.state)
                && (Date.parse(String(run.updatedAt || "")) || 0) > savedAt
            );
            if (finishedAfter) state.pendingNextRun.delete(taskId);
        }
        syncSlimRunBar();
        renderRecentRecords();
        scheduleSync();
    }, pageEvents);

    document.addEventListener("stowling:craft-restock-results-updated", () => {
        state.lastPinnedSig = "";
        scheduleSync();
    }, pageEvents);

    document.addEventListener("stowling:task-saved", () => {
        if (stage.dataset.mode === "config" && state.active && !state.active.isDraft
                && state.active.taskId && isCardActive(state.active.card)) {
            state.pendingNextRun.set(state.active.taskId, Date.now());
            renderStatusBanner();
            scheduleSync();
        }
    }, pageEvents);

    document.addEventListener("stowling:task-drafts-changed", () => {
        renderDraftCards();
        scheduleSync();
    }, pageEvents);

    for (const evtName of ["stowling:refresh-task-status", "stowling:task-switch-changed", "stowling:auto-task-count"]) {
        document.addEventListener(evtName, () => scheduleSync(), pageEvents);
    }

    cardGrid.addEventListener("change", () => scheduleSync());

    // Clicking anywhere on a saved card in the 3-column grid opens it in the Hero Stage
    cardGrid.addEventListener("click", (event) => {
        const target = event.target;
        if (!(target instanceof Element)) return;
        const issueHint = target.closest(".task-card-d4-hint.is-issue-link");
        if (issueHint) {
            event.stopPropagation();
            focusPinnedIssue(issueHint.dataset.issueKey || "");
            return;
        }
        if (target.closest("input, button, a, label, select, textarea, summary, details, .task-switch-help, .craft-restock-result")) {
            return;
        }
        const card = target.closest("article.pickup-task-module");
        if (!card || card.classList.contains("is-draft-card")) return;
        const expand = card.querySelector(".pickup-task-expand");
        if (expand && !expand.disabled) expand.click();
    });

    // Mode switching & back-to-monitor controls
    el.modeMonitor?.addEventListener("click", () => closeActiveTask());
    el.backMonitor?.addEventListener("click", () => closeActiveTask());
    el.slimBar?.addEventListener("click", () => closeActiveTask());
    el.issuePill?.addEventListener("click", () => focusPinnedIssue());

    // Filter pills & search box
    el.filterGroup?.addEventListener("click", (event) => {
        const btn = event.target instanceof Element ? event.target.closest("[data-task-filter]") : null;
        if (!btn) return;
        state.filter = btn.dataset.taskFilter || "all";
        for (const pill of el.filterGroup.querySelectorAll("[data-task-filter]")) {
            pill.setAttribute("aria-pressed", String(pill === btn));
        }
        enhanceCardsAndFilter();
    });

    el.searchInput?.addEventListener("input", () => {
        state.search = String(el.searchInput.value || "").trim();
        enhanceCardsAndFilter();
    });

    // New Task Creator Dialog
    el.openCreator?.addEventListener("click", () => {
        if (!el.creatorDialog) return;
        if (typeof el.creatorDialog.showModal === "function") el.creatorDialog.showModal();
        else el.creatorDialog.setAttribute("open", "");
    });

    el.closeCreator?.addEventListener("click", () => {
        if (!el.creatorDialog) return;
        if (typeof el.creatorDialog.close === "function") el.creatorDialog.close();
        else el.creatorDialog.removeAttribute("open");
    });

    el.creatorDialog?.addEventListener("click", (event) => {
        if (event.target === el.creatorDialog) {
            if (typeof el.creatorDialog.close === "function") el.creatorDialog.close();
            return;
        }
        const btn = event.target instanceof Element ? event.target.closest(".move-task-option") : null;
        if (btn && !btn.disabled) {
            queueMicrotask(() => {
                if (typeof el.creatorDialog.close === "function" && el.creatorDialog.open) {
                    el.creatorDialog.close();
                }
            });
        }
    });

    // Observe progress meter updates to keep Slim Live Run Bar in sync
    if (typeof MutationObserver === "function") {
        if (el.progressCard) {
            progressObserver = new MutationObserver(() => {
                syncSlimRunBar();
                progressObserver?.takeRecords();
            });
            progressObserver.observe(el.progressCard, {
                childList: true, subtree: true, characterData: true, attributes: true
            });
        }
        cardGridObserver = new MutationObserver((records) => {
            const meaningful = records.some((record) => {
                const target = record.target;
                if (target instanceof Element && target.closest(".task-card-d4-foot")) return false;
                return true;
            });
            if (meaningful) scheduleSync();
        });
        cardGridObserver.observe(cardGrid, {
            childList: true, subtree: true, attributes: true,
            attributeFilter: ["checked", "disabled", "hidden", "data-task-kind", "data-tone"]
        });
        if (el.selectionPanel) {
            selectionObserver = new MutationObserver(() => scheduleSync());
            selectionObserver.observe(el.selectionPanel, {
                subtree: true, attributes: true, attributeFilter: ["disabled", "hidden"]
            });
        }
    }

    window.Stowling?.onLeave?.(() => {
        clearTimeout(state.pinnedFlashTimer);
        progressObserver?.disconnect();
        cardGridObserver?.disconnect();
        selectionObserver?.disconnect();
    });

    syncSlimRunBar();
    progressObserver?.takeRecords();
    renderDraftCards();
    runSyncedEnhance();
})();
