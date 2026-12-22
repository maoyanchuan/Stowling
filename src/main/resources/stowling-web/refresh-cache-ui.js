(() => {
    "use strict";

    const moduleId = "REFRESH_CONTAINER_CACHE";
    const runLabels = Object.freeze({
        QUEUED: "排队中",
        RUNNING: "运行中",
        WAITING: "运行中",
        INTERRUPTING: "正在停止",
        INTERRUPTION_FAILED: "收尾失败"
    });

    /** @param {object} task @returns {boolean} */
    function isRefreshTask(task) {
        const step = task?.steps?.[0];
        return task?.steps?.length === 1 && step?.moduleId === moduleId
            && String(step.parameters?.markerOnly).toLowerCase() !== "true";
    }

    /** @param {object} parameters @returns {object} */
    function settings(parameters = {}) {
        return {
            targetRefs: readTargets(parameters),
            ...(String(parameters.smartRefresh) === "true" ? {smartRefresh: true} : {})
        };
    }

    /** @param {object} draft @returns {object} */
    function parameters(draft) {
        const refs = Array.isArray(draft?.targetRefs)
            ? [...new Set(draft.targetRefs.filter(value => typeof value === "string" && value))]
            : [];
        if (!refs.length) {
            throw new Error("请选择刷新选区");
        }
        return {
            targetRefs: JSON.stringify(refs),
            ...(draft.smartRefresh ? {smartRefresh: "true"} : {})
        };
    }

    /** @param {object} parameters @returns {string[]} */
    function readTargets(parameters) {
        const values = parameters.targetRefs === undefined
            ? [parameters.targetRef].filter(Boolean) : JSON.parse(parameters.targetRefs);
        if (!Array.isArray(values) || values.some(value => typeof value !== "string" || !value)) {
            throw new Error("选区列表格式无效");
        }
        return [...new Set(values)];
    }

    /** @param {string[]} saved @param {string[]} selected @returns {string[]} */
    function selectionOrder(saved, selected) {
        return [...saved.filter(value => selected.includes(value)),
            ...selected.filter(value => !saved.includes(value))];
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

    globalThis.StowlingRefreshCacheModel = Object.freeze({
        isRefreshTask, settings, parameters, schedulePayload, taskSwitch, selectionOrder
    });
    if (typeof document === "undefined") return;

    const S = window.Stowling;
    const Settings = window.StowlingSettings;
    const Autosave = window.StowlingTaskAutosave;
    const Drafts = window.StowlingTaskDrafts;
    const endpoint = "/v1/tasks";
    /** @param {string} value @returns {HTMLElement} */
    const id = (value) => document.getElementById(value);
    const add = id("new-refresh-cache-task");
    const draftCard = id("refresh-cache-editor");
    const draftToggle = id("toggle-refresh-cache-draft");
    const draftBody = id("refresh-cache-draft-body");
    const form = id("refresh-cache-form");
    const fieldset = form.querySelector("fieldset");
    const list = id("refresh-cache-list");
    const strategy = id("refresh-strategy");
    const target = id("refresh-cache-target");
    let selection = [];
    const mode = id("refresh-schedule-mode");
    const time = id("refresh-daily-time");
    const interval = id("refresh-interval");
    const unit = id("refresh-interval-unit");
    const yieldSelect = id("refresh-yield");
    const remove = id("delete-refresh-task");
    const message = id("refresh-cache-message");
    const selects = window.StowlingTaskSelect?.create(form);
    const flow = window.StowlingTaskFlow?.create(id("refresh-flow-section"), {
        initialStep: "targets",
        hasSkippable: false,
        onStepChange: () => selects?.refresh(true),
        onReset(key) {
            if (!current || busy || saving || switching || !canEdit()) return;
            if (key === "schedule") {
                mode.value = "MANUAL";
            } else if (key === "interrupt") {
                yieldSelect.value = "IMMEDIATE";
            } else {
                return;
            }
            editVersion += 1;
            current.dirty = true;
            controls();
            page.changed();
        }
    });
    const browserZone = Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC";
    const savedCards = new Map();
    let formHost = draftBody;
    let nextTimes = new Map();
    let runStates = new Map();
    let recentRuns = [];
    let enabledSchedules = new Set();
    let pendingSwitch = null;
    let locations = new Map();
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
        source: "refresh-cache", form, message,
        draftToggle, autosave, problem,
        expanded: () => current?.expanded,
        collapse() {
            current.expanded = false;
            controls();
        }
    });

    function refreshError() {
        if (!selection.length || selection.some(ref => !locations.has(ref))) return "请选择有效的刷新选区";
        if (mode.value === "DAILY" && !time.value) return "请输入每天触发时间";
        if (mode.value === "INTERVAL" && interval.validity?.valid === false) return "请输入有效的正整数时间间隔";
        return "";
    }

    function problem(reason) {
        const located = page.locate(reason || refreshError(), [
            [/选区|区域|分类区/, "refresh-cache-target"], [/间隔/, "refresh-interval"],
            [/每天|触发时间/, "refresh-daily-time"]
        ]);
        if (located?.[0]) {
            flow?.revealField(located[0]);
            controls();
        }
        return located;
    }

    const canView = () => (typeof S.canViewTask === "function"
        ? S.canViewTask("refresh_cache") : true);
    const canRun = () => (typeof S.canRunTask === "function"
        ? S.canRunTask("refresh_cache") : true);
    const canEdit = () => (typeof S.canEditTask === "function"
        ? S.canEditTask("refresh_cache") : true);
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

    /** @param {object} run @returns {string} */
    function refreshResultLabel(run) {
        const clean = String(run?.message || "")
            .replace(/^第 [\d.]+ 步（[^）]+）执行失败[:：]\s*/, "")
            .trim();
        switch (run?.state) {
            case "RUNNING":
                return clean || "刷新缓存中";
            case "WAITING":
                return clean || "等待中";
            case "INTERRUPTING":
                return "正在停止";
            case "INTERRUPTION_FAILED":
                return clean ? `停止失败：${clean}` : "停止失败";
            case "SUCCEEDED":
                return clean || "缓存刷新完成";
            case "CANCELLED":
                return clean || "已取消刷新";
            case "FAILED":
                return clean ? `刷新失败：${clean}` : "刷新失败";
            case "SKIPPED":
                return clean || "已跳过";
            case "PREEMPTED":
                return clean || "已中断";
            default:
                return clean;
        }
    }

    /** @returns {void} */
    function controls() {
        for (const option of target.options) {
            option.dataset.selectionOrder = String(selection.indexOf(option.value));
        }
        const cleanName = text => String(text || "")
            .replace(/^(?:区域|分类区|坐标|点位|仓库|文件夹)\s*·\s*/, "")
            .replace(/（\d+\s*个[^）]+）\s*$/, "").trim();
        const names = selection.map(value => cleanName(locations.get(value)) || "已失效选区：" + value);
        id("refresh-target-order").textContent = names.length > 1
            ? (strategy.value === "smart" ? "跨区规划路线，合并检查 " + names.length + " 个选区"
                : "执行顺序：" + names.join(" → ")) : "";
        id("refresh-target-order").hidden = names.length < 2;
        void Settings.reveal(id("refresh-daily-field"), mode.value === "DAILY");
        void Settings.reveal(id("refresh-interval-field"), mode.value === "INTERVAL");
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
        remove.hidden = !selectedTaskId || !editAllowed;
        remove.disabled = disabled || !editAllowed || editingRunning;
        if (flow) {
            const targetInvalid = !selection.length || selection.some(value => !locations.has(value));
            const targetSummary = !selection.length ? "请选择选区"
                : targetInvalid ? "含已失效选区"
                : names.length === 1 ? names[0]
                : `${names[0]} 等 ${names.length} 项`;
            let scheduleState = "default";
            let scheduleTag = "默认";
            let scheduleTagClass = "is-skip";
            let scheduleVal = "仅手动";
            if (mode.value === "DAILY") {
                if (time.value) {
                    scheduleState = "active";
                    scheduleTag = "生效";
                    scheduleTagClass = "is-req";
                    scheduleVal = `每天 ${time.value}`;
                } else {
                    scheduleState = "missing";
                    scheduleTag = "待填";
                    scheduleTagClass = "is-miss";
                    scheduleVal = "请设触发时间";
                }
            } else if (mode.value === "INTERVAL") {
                const minutes = Number(interval.value) * Number(unit.value);
                if (Number.isSafeInteger(minutes) && minutes >= 1) {
                    scheduleState = "active";
                    scheduleTag = "生效";
                    scheduleTagClass = "is-req";
                    scheduleVal = intervalLabel(minutes);
                } else {
                    scheduleState = "missing";
                    scheduleTag = "待填";
                    scheduleTagClass = "is-miss";
                    scheduleVal = "请设有效间隔";
                }
            }
            const yieldCustom = yieldSelect?.value && yieldSelect.value !== "IMMEDIATE";
            const chosenYield = yieldSelect?.selectedOptions?.[0]
                || Array.from(yieldSelect?.options || []).find(option => option.value === yieldSelect?.value);
            const yieldLabel = chosenYield?.textContent?.trim() || "随时中断";
            flow.render([
                {
                    key: "targets", idx: "01", name: "刷新选区",
                    state: targetInvalid ? "missing" : "active",
                    tag: targetInvalid ? "待填" : "必选",
                    tagClass: targetInvalid ? "is-miss" : "is-req",
                    val: targetSummary
                },
                {
                    key: "schedule", idx: "02", name: "触发方式",
                    state: scheduleState,
                    tag: scheduleTag,
                    tagClass: scheduleTagClass,
                    val: scheduleVal,
                    canReset: mode.value !== "MANUAL",
                    resetLabel: "恢复默认"
                },
                {
                    key: "interrupt", idx: "03", name: "中断方式",
                    state: yieldCustom ? "active" : "default",
                    tag: yieldCustom ? "生效" : "默认",
                    tagClass: yieldCustom ? "is-req" : "is-skip",
                    val: yieldLabel,
                    canReset: Boolean(yieldCustom),
                    resetLabel: "恢复默认",
                    dashedIncoming: true
                }
            ]);
        }
        selects?.refresh(true);
        const isDraft = current?.task === null;
        draftCard.hidden = !isDraft;
        draftToggle.disabled = disabled;
        page.disclose(draftToggle, draftBody, isDraft && current.expanded, "刷新缓存",
            isDraft ? (current?.localDraftId || "") : "");
        for (const [taskId, {button, body, toggle, status, result}] of savedCards) {
            const selected = current?.task?.id === taskId;
            const dirty = selected && current.dirty;
            const scheduled = Boolean(schedules[taskId]);
            const state = taskSwitch(scheduled, enabledSchedules.has(taskId), runStates.get(taskId));
            const savedTask = tasks.find((task) => task.id === taskId);
            const taskSettings = settings(savedTask?.steps[0].parameters);
            const refs = selected ? selection : taskSettings.targetRefs;
            const invalid = !refs.length || refs.some(value => !locations.has(value));
            const blocked = invalid && !state.checked;
            const pending = pendingSwitch?.id === taskId;
            const stopBlocked = state.checked && !admin;
            button.disabled = disabled;
            toggle.checked = pending ? pendingSwitch.enabled : state.checked;
            toggle.disabled = disabled || pending || dirty || blocked
                || (state.stopping && !state.checked)
                || (!state.checked && !runAllowed) || stopBlocked;
            toggle.setAttribute("aria-busy", String(pending));
            toggle.title = stopBlocked ? "仅管理员可停止正在运行的任务"
                : !state.checked && !runAllowed ? "当前账号仅有查看权限"
                : blocked ? "请选择有效选区"
                : dirty ? "修改保存后可切换任务"
                : state.checked ? "停止任务" : "启动任务";
            status.textContent = dirty ? "未保存修改" : state.label;
            const lastRun = latestRunFor(taskId);
            const resultText = lastRun ? refreshResultLabel(lastRun) : "";
            result.hidden = !resultText;
            if (result.textContent !== resultText) {
                result.textContent = resultText;
            }
            page.disclose(button, body, selected && current.expanded, "刷新缓存");
        }
    }

    /** @returns {void} */
    function syncCount() {
        document.dispatchEvent(new CustomEvent("stowling:refresh-task-count", {
            detail: {count: tasks.filter(isRefreshTask).length, draftActive: current?.task === null}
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

    /** @param {number} minutes @returns {string} */
    function intervalLabel(minutes) {
        return minutes % 60 === 0 ? "每隔 " + minutes / 60 + " 小时"
            : "每隔 " + minutes + " 分钟";
    }

    /** @param {string} path @returns {SVGElement} */
    function icon(path) {
        const namespace = "http://www.w3.org/2000/svg";
        const svg = document.createElementNS(namespace, "svg");
        for (const [key, value] of Object.entries({width: "18", height: "18",
            viewBox: "0 0 24 24", fill: "none", stroke: "currentColor",
            "stroke-width": "1.8", "stroke-linecap": "round", "stroke-linejoin": "round",
            "aria-hidden": "true"})) {
            svg.setAttribute(key, value);
        }
        const shape = document.createElementNS(namespace, "path");
        shape.setAttribute("d", path);
        svg.append(shape);
        return svg;
    }

    /** @returns {SVGElement} */
    function refreshTaskIcon() {
        const ns = "http://www.w3.org/2000/svg";
        const svg = document.createElementNS(ns, "svg");
        for (const [key, value] of Object.entries({width: "32", height: "32",
            viewBox: "0 0 32 32", fill: "none", stroke: "currentColor",
            "stroke-width": "1.65", "stroke-linecap": "round", "stroke-linejoin": "round",
            "aria-hidden": "true"})) {
            svg.setAttribute(key, value);
        }
        const body = document.createElementNS(ns, "rect");
        for (const [k, v] of Object.entries({x: "4", y: "10", width: "24", height: "17",
            rx: "2.5", fill: "var(--tile-top)"})) body.setAttribute(k, v);
        const lid = document.createElementNS(ns, "rect");
        for (const [k, v] of Object.entries({x: "3", y: "6", width: "26", height: "6",
            rx: "1.8", fill: "var(--tile-left)"})) lid.setAttribute(k, v);
        const arcs = document.createElementNS(ns, "path");
        arcs.setAttribute("d", "M12.5 18.5a3.5 3.5 0 0 1 6.2-2.2M19.5 18.5a3.5 3.5 0 0 1-6.2 2.2");
        const heads = document.createElementNS(ns, "path");
        heads.setAttribute("d", "M19 14.3v2.3h-2.3M13 22.7v-2.3h2.3");
        svg.append(body, lid, arcs, heads);
        return svg;
    }

    /** @returns {void} */
    function renderRows() {
        const refreshTasks = tasks.filter(isRefreshTask);
        const keep = new Set(refreshTasks.map((task) => task.id));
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
        for (const task of refreshTasks) {
            let row = savedCards.get(task.id);
            if (!row) {
                const card = S.element("article", "pickup-task-module refresh-cache-task-module");
                card.dataset.taskId = task.id;
                const header = S.element("div", "pickup-task-header");
                const title = S.element("h3", "pickup-task-title");
                const titleText = S.element("span", "", task.name);
                title.append(refreshTaskIcon(), titleText);
                const edit = S.element("button", "pickup-task-expand");
                edit.type = "button";
                edit.append(icon("m6 9 6 6 6-6"));
                const body = S.element("div", "pickup-task-body");
                body.id = "refresh-cache-body-" + task.id;
                void Settings.reveal(body, current?.task?.id === task.id && current.expanded);
                edit.setAttribute("aria-controls", body.id);
                const nextLabel = S.element("p", "refresh-task-timing field-message");
                const result = S.element("p", "move-task-result");
                result.setAttribute("role", "status");
                result.setAttribute("aria-live", "polite");
                result.hidden = true;
                const status = S.element("span", "visually-hidden");
                status.id = "refresh-cache-status-" + task.id;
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
                card.append(header, result, body, status);
                row = {card, titleText, button: edit, body, toggle, status, nextLabel, result};
                savedCards.set(task.id, row);
            } else {
                row.titleText.textContent = task.name;
                row.toggle.setAttribute("aria-label", "运行任务：" + task.name);
            }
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

    /** @param {string[]} selected @returns {void} */
    function renderOptions(selected) {
        selection = [...selected];
        target.replaceChildren();
        for (const [value, label] of locations) target.append(new Option(label, value));
        for (const value of selection) {
            if (!locations.has(value)) target.append(new Option("已失效选区：" + value, value));
        }
        for (const option of target.options) {
            option.selected = selection.includes(option.value);
            option.dataset.selectionOrder = String(selection.indexOf(option.value));
        }
        window.StowlingResourcePicker?.group(target, undefined, "regions", false);
    }

    /** @param {object|null} task @returns {void} */
    function fillForm(task) {
        id("refresh-yield").value = task?.cleanupPolicy?.yieldMode || "IMMEDIATE";
        const draft = settings(task?.steps?.[0]?.parameters);
        const schedule = task && schedules[task.id];
        current.zone = schedule?.zoneId || browserZone;
        strategy.value = draft.smartRefresh ? "smart" : "full";
        renderOptions(draft.targetRefs);
        mode.value = schedule?.mode || "MANUAL";
        time.value = schedule?.time || "04:00";
        const minutes = schedule?.intervalMinutes || 60;
        unit.value = minutes % 60 === 0 ? "60" : "1";
        interval.value = String(minutes / Number(unit.value));
        id("refresh-zone").textContent = current.zone;
        flow?.resetView("targets");
        remove.hidden = !task;
        page.showMessage(task ? "" : "选择选区后自动保存");
    }

    /** @param {object|null} task @returns {void} */
    function open(task = null) {
        const row = task ? savedCards.get(task.id) : {button: draftToggle, body: draftBody};
        if (busy || saving || switching || !ready || !S.isConnected() || !row) return;
        if (current && current.task?.id === task?.id) {
            current.expanded = !current.expanded;
        } else {
            if (!page.switchDraft(current?.dirty, Boolean(current?.localDraftId && Drafts?.get(current.localDraftId)))) return;
            current = {task, revision, expanded: true, dirty: false, zone: browserZone,
                schedule: task ? schedules[task.id] : undefined,
                localDraftId: task ? "" : (Drafts?.newId("refresh-cache") || "")};
            row.body.append(form);
            formHost = row.body;
            fillForm(task);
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
            const saved = taskId && tasks.find((task) => task.id === taskId && isRefreshTask(task));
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
    async function loadResources() {
        const [response, resources] = await Promise.all([
            S.request(endpoint),
            window.StowlingResourcePicker.load()
        ]);
        locations = new Map();
        for (const {value, label} of window.StowlingResourcePicker.folderOptions?.(
                resources, ["category-zone", "region", "warehouse"]) || []) {
            locations.set(value, label);
        }
        for (const warehouse of resources.catalog?.warehouses || []) {
            locations.set("warehouse:" + warehouse.id, "储存区 · " + warehouse.name);
        }
        for (const region of resources.regions || []) {
            locations.set("region:" + region.id, "区域 · " + region.name);
        }
        for (const zone of resources.categoryZones || []) {
            locations.set("category-zone:" + zone.id, "分类区 · " + zone.name);
        }
        if (current) renderOptions(selection);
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
            S.handleError(error, "读取刷新任务失败");
        } finally {
            loading = false;
            busy = false;
            controls();
        }
    }

    /** @param {object|null} [detail] @returns {void} */
    function changed(detail = null) {
        document.dispatchEvent(detail
            ? new CustomEvent("stowling:refresh-tasks-changed", {detail})
            : new Event("stowling:refresh-tasks-changed"));
        document.dispatchEvent(detail
            ? new CustomEvent("stowling:tasks-changed", {detail})
            : new Event("stowling:tasks-changed"));
    }

    /** @returns {Promise<void>} */
    async function save() {
        if (!current?.dirty || busy || loading || saving || switching || !S.isConnected()) return;
        const version = editVersion;
        const previousRevision = revision;
        try {
            const taskId = current.task?.id;
            const error = refreshError();
            if (error) return page.showMessage(error, true);
            const payload = {
                cleanupPolicy: {...current.task?.cleanupPolicy, yieldMode: id("refresh-yield").value},
                schedule: schedulePayload({
                    mode: mode.value,
                    time: time.value,
                    zoneId: current.zone,
                    intervalMinutes: Number(interval.value) * Number(unit.value)
                }),
                steps: [{
                    ...(taskId ? {id: current.task.steps[0].id} : {}),
                    moduleId,
                    parameters: parameters({targetRefs: selection, smartRefresh: strategy.value === "smart"})
                }]
            };
            if (taskId) {
                payload.revision = current.revision;
                for (const key of ["priority", "repeatWhenIdle", "interruptionMode",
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
                        (latest) => ({task: latest.tasks.find((task) => task.id === taskId),
                            schedule: latest.schedules[taskId]})))
                : await Autosave.write(endpoint, "POST", payload);
            if (current.localDraftId) {
                Drafts?.remove(current.localDraftId);
                current.localDraftId = "";
            }
            const savedId = response.taskId || taskId;
            current.task = response.tasks.find((task) => task.id === savedId);
            if (editVersion === version) {
                current.dirty = false;
            }
            remove.hidden = false;
            apply(response, false);
            changed(taskId ? {
                source: "refresh-cache",
                action: "update",
                previousRevision,
                revision: response.revision
            } : null);
            page.showMessage(current.dirty ? "未保存修改" : "已自动保存");
        } catch (error) {
            page.showMessage(error.message, true);
        } finally {
            saving = false;
            controls();
        }
    }

    /** @param {string} taskId @param {boolean} enabled @returns {Promise<void>} */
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
            /** @returns {Promise<object>} */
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
                ? response.scheduleEnabled ? "已开启定时刷新" : "刷新缓存任务已提交"
                : response.runState === "INTERRUPTING" ? "正在停止刷新任务" : "刷新任务已暂停");
        } catch (error) {
            if (enabled) page.startFailed(savedCards.get(taskId)?.toggle, error);
            S.handleError(error, "切换刷新缓存任务失败");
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
                || !window.confirm("删除刷新缓存任务「" + task.name + "」？")) return;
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
            S.showToast("刷新缓存任务已删除");
        } catch (error) {
            S.handleError(error, "删除刷新缓存任务失败");
        } finally {
            busy = false;
            controls();
        }
    }

    page.bindEntry(add, () => current?.task === null, () => open());
    draftToggle.addEventListener("click", () => open());
    remove.addEventListener("click", () => void deleteTask());
    target.addEventListener("input", () => {
        selection = selectionOrder(selection,
            Array.from(target.selectedOptions, option => option.value));
    });
    form.addEventListener("input", () => {
        if (!current) return;
        editVersion += 1;
        current.dirty = true;
        if (!current.task && current.localDraftId) {
            const err = refreshError();
            if (err) {
                Drafts?.save({
                    id: current.localDraftId,
                    type: "refresh-cache",
                    name: "草稿 · 新建刷新缓存",
                    kindLabel: "刷新缓存",
                    missingText: err,
                    data: {
                        targetRefs: [...selection], smartRefresh: strategy.value === "smart",
                        mode: mode.value,
                        time: time.value,
                        interval: interval.value,
                        unit: unit.value,
                        yieldMode: id("refresh-yield").value
                    }
                });
            }
        }
        page.changed();
        controls();
    });
    Drafts?.register("refresh-cache", {
        open(saved, options = {}) {
            if (busy || saving || switching || !ready || !S.isConnected()) return;
            if (!page.switchDraft(current?.dirty, Boolean(current?.localDraftId && Drafts?.get(current.localDraftId)))) return;
            current = {task: null, revision, expanded: true, dirty: true, zone: browserZone,
                schedule: undefined, localDraftId: saved.id};
            draftBody.append(form);
            formHost = draftBody;
            fillForm(null);
            const d = saved.data || {};
            strategy.value = d.smartRefresh ? "smart" : "full";
            renderOptions(Array.isArray(d.targetRefs) ? d.targetRefs : []);
            if (d.mode) mode.value = d.mode;
            if (d.time) time.value = d.time;
            if (d.interval) interval.value = String(d.interval);
            if (d.unit) unit.value = String(d.unit);
            if (d.yieldMode) id("refresh-yield").value = d.yieldMode;
            page.claim();
            controls();
            syncCount();
            const err = refreshError();
            if (err) {
                page.showMessage(err, Boolean(options.locateMissing));
                if (options.locateMissing) problem(err);
            } else {
                page.changed();
            }
        },
        discard(draftId) {
            if (current?.localDraftId === draftId) {
                close();
            }
        }
    });
    id("refresh-move-tasks").addEventListener("click", () => void load());
    document.addEventListener("stowling:tasks-changed", (event) => {
        const detail = event?.detail;
        if (detail?.source === "refresh-cache") return;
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
        nextTimes = new Map(event.detail.triggers.filter((trigger) => trigger.type === "SCHEDULED")
            .map((trigger) => [trigger.targetTaskId, trigger.nextAt]));
        runStates = new Map(event.detail.pending.map((run) => [run.taskId, run.state]));
        renderNextTimes();
        controls();
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:task-runs-updated", ({detail}) => {
        recentRuns = Array.isArray(detail?.runs) ? detail.runs : [];
        controls();
    }, window.Stowling?.pageEvents);
    S.onConnected(load);
})();
