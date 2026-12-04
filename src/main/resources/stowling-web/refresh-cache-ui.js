(() => {
    "use strict";

    const moduleId = "REFRESH_CONTAINER_CACHE";
    const experiments = Object.freeze([
        ["multiAreaEnabled", "多选区按选择顺序刷新", "refresh-multi-area-sequence"]
    ]);
    const runLabels = Object.freeze({
        QUEUED: "排队中",
        RUNNING: "运行中",
        WAITING: "运行中",
        INTERRUPTING: "正在停止",
        INTERRUPTION_FAILED: "收尾失败"
    });
    const defaultKinds = Object.freeze({
        chests: true,
        barrels: true,
        shulkerBoxes: true,
        otherContainers: false
    });

    /** @param {object} task @returns {boolean} */
    function isRefreshTask(task) {
        const step = task?.steps?.[0];
        return task?.steps?.length === 1 && step?.moduleId === moduleId
            && String(step.parameters?.markerOnly).toLowerCase() !== "true";
    }

    /** @param {object} parameters @returns {object} */
    function settings(parameters = {}) {
        const kinds = Object.fromEntries(Object.entries(defaultKinds).map(([name, enabled]) => {
            const value = parameters[name];
            return [name, value === undefined ? enabled : String(value).toLowerCase() === "true"];
        }));
        return {
            kinds,
            targetRefs: readTargets(parameters),
            categoryStorageOnlyEnabled:
                String(parameters.categoryStorageOnlyEnabled).toLowerCase() === "true",
            ...Object.fromEntries(experiments.map(([key]) =>
                [key, String(parameters[key]).toLowerCase() === "true"]))
        };
    }

    /** @param {object} draft @returns {object} */
    function parameters(draft) {
        if (!Object.values(draft.kinds).some(Boolean)) {
            throw new Error("至少启用一类容器");
        }
        return {
            targetRefs: JSON.stringify(draft.targetRefs),
            ...Object.fromEntries(Object.entries(draft.kinds).map(([key, value]) =>
                [key, String(value)])),
            categoryStorageOnlyEnabled: String(Boolean(draft.categoryStorageOnlyEnabled)),
            ...Object.fromEntries(experiments.map(([key]) => [key, String(Boolean(draft[key]))])),
            scanMarkers: "false",
            includeMarkersInInventory: "false"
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
    const target = id("refresh-cache-target");
    const categoryStorage = Settings.switchControl(id("refresh-category-storage-only"));
    const experimentControls = Object.fromEntries(experiments.map(([key, , control]) =>
        [key, Settings.switchControl(id(control))]));
    const experimentMenu = id("refresh-experiments-settings");
    const experimentToggle = id("refresh-experiments-toggle");
    const experimentBody = id("refresh-experiments-body");
    let experimentsExpanded = false;
    let selection = [];
    const kinds = [...form.querySelectorAll("[data-refresh-kind]")]
        .map((input) => Settings.switchControl(input));
    const kindSelection = id("refresh-kind-selection");
    const kindDisclosure = Settings.bindDisclosure(id("refresh-kind-settings"),
        id("refresh-kind-summary"), id("refresh-kind-options"));
    const mode = id("refresh-schedule-mode");
    const time = id("refresh-daily-time");
    const interval = id("refresh-interval");
    const unit = id("refresh-interval-unit");
    const remove = id("delete-refresh-task");
    const message = id("refresh-cache-message");
    const selects = window.StowlingTaskSelect.create(form);
    const browserZone = Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC";
    const savedCards = new Map();
    let formHost = draftBody;
    let nextTimes = new Map();
    let runStates = new Map();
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

    /** @param {HTMLElement} button @param {HTMLElement} body
     * @param {boolean} expanded @returns {void} */
    function disclose(button, body, expanded) {
        button.setAttribute("aria-expanded", String(expanded));
        button.setAttribute("aria-label", (expanded ? "收起" : "展开") + "刷新缓存设置");
        body.inert = !expanded;
        void Settings.reveal(body, expanded);
    }

    const canView = () => (typeof S.canViewTask === "function"
        ? S.canViewTask("refresh_cache") : true);
    const canRun = () => (typeof S.canRunTask === "function"
        ? S.canRunTask("refresh_cache") : true);
    const canEdit = () => (typeof S.canEditTask === "function"
        ? S.canEditTask("refresh_cache") : true);
    const isAdmin = () => (typeof S.canManageRuntime === "function"
        ? S.canManageRuntime() : true);

    /** @returns {void} */
    function controls() {
        const layout = selection.some(value => value.startsWith("category-zone:"));
        id("refresh-cache-target-note").textContent = layout && !categoryStorage.checked
            ? "请启用下方的“分类区仅刷新储存容器”开关。"
            : layout ? "只刷新各绑定组储存区内已启用类型的容器，不打开识别区箱子。"
                : "按选择顺序逐区刷新，各选区内就近开箱。";
        const debug = Boolean(window.StowlingTaskDebugMode?.enabled());
        experimentMenu.hidden = !debug;
        experimentMenu.inert = !debug;
        const expanded = debug && experimentsExpanded;
        experimentToggle.setAttribute("aria-expanded", String(expanded));
        void Settings.reveal(experimentBody, expanded);
        const enabledExperiments = experiments
            .filter(([key]) => experimentControls[key].checked)
            .map(([, label]) => label);
        id("refresh-experiments-summary").textContent = enabledExperiments.length
            ? "已开启：" + enabledExperiments.join("、") : "未启用";
        for (const option of target.options) {
            option.dataset.selectionOrder = String(selection.indexOf(option.value));
        }
        const names = selection.map(value => locations.get(value) || "已失效选区：" + value);
        id("refresh-target-order").textContent = names.length > 1
            ? "执行顺序：" + names.join(" → ") : "";
        id("refresh-target-order").hidden = names.length < 2;
        void Settings.reveal(id("refresh-daily-field"), mode.value === "DAILY");
        void Settings.reveal(id("refresh-interval-field"), mode.value === "INTERVAL");
        time.disabled = mode.value !== "DAILY";
        unit.disabled = interval.disabled = mode.value !== "INTERVAL";
        const enabledKinds = kinds.filter((input) => input.checked)
            .map((input) => input.labels[0].textContent.trim());
        kindSelection.textContent = enabledKinds.join("、") || "未选择容器";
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
        fieldset.disabled = disabled || !editAllowed || editingRunning;
        remove.hidden = !selectedTaskId || !editAllowed;
        remove.disabled = disabled || !editAllowed || editingRunning;
        const isDraft = current?.task === null;
        draftCard.hidden = !isDraft;
        draftToggle.disabled = disabled;
        disclose(draftToggle, draftBody, isDraft && current.expanded);
        for (const [taskId, {button, body, toggle, status, experimentStatus}] of savedCards) {
            const selected = current?.task?.id === taskId;
            const dirty = selected && current.dirty;
            const scheduled = Boolean(schedules[taskId]);
            const state = taskSwitch(scheduled, enabledSchedules.has(taskId), runStates.get(taskId));
            const savedTask = tasks.find((task) => task.id === taskId);
            const taskSettings = settings(savedTask?.steps[0].parameters);
            const enabled = selected ? categoryStorage.checked
                : taskSettings.categoryStorageOnlyEnabled;
            const refs = selected ? selection : taskSettings.targetRefs;
            const category = refs.some(value => value.startsWith("category-zone:"));
            const multi = selected ? experimentControls.multiAreaEnabled.checked
                : taskSettings.multiAreaEnabled;
            const invalid = !refs.length || refs.some(value => !locations.has(value));
            const blocked = (invalid || category && !enabled || refs.length > 1 && !multi)
                && !state.checked;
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
                : blocked ? invalid ? "请选择有效选区"
                : category && !enabled ? "请先开启分类区仅刷新储存容器"
                    : "请在实验性设置中开启多选区按选择顺序刷新"
                : dirty ? "修改保存后可切换任务"
                : state.checked ? "停止任务" : "启动任务";
            status.textContent = dirty ? "未保存修改" : state.label;
            const active = experiments
                .filter(([key]) => selected ? experimentControls[key].checked : taskSettings[key])
                .map(([, label, code]) => label + "（" + code + "）");
            experimentStatus.textContent = active.join("、");
            experimentStatus.hidden = !active.length;
            disclose(button, body, selected && current.expanded);
        }
        selects.refresh(true);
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
            label.textContent = schedule?.mode === "DAILY" ? "每天 " + schedule.time
                : schedule ? intervalLabel(schedule.intervalMinutes) : "仅手动";
            label.title = schedule?.zoneId || "";
            if (schedule && enabledSchedules.has(taskId) && next) {
                const formatted = new Intl.DateTimeFormat("zh-CN", {timeZone: zone,
                    month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit"})
                    .format(new Date(next));
                label.textContent = "下次触发 " + formatted;
                label.title = zone;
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
                const experimentStatus = S.element("p", "task-experiment-active field-message");
                experimentStatus.setAttribute("role", "status");
                card.append(header, body, status, experimentStatus);
                row = {card, titleText, button: edit, body, toggle, status, nextLabel,
                    experimentStatus};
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
        const draft = settings(task?.steps?.[0]?.parameters);
        const schedule = task && schedules[task.id];
        current.zone = schedule?.zoneId || browserZone;
        renderOptions(draft.targetRefs);
        for (const input of kinds) input.checked = draft.kinds[input.dataset.refreshKind];
        categoryStorage.checked = draft.categoryStorageOnlyEnabled;
        for (const [key] of experiments) experimentControls[key].checked = draft[key];
        mode.value = schedule?.mode || "MANUAL";
        time.value = schedule?.time || "04:00";
        const minutes = schedule?.intervalMinutes || 60;
        unit.value = minutes % 60 === 0 ? "60" : "1";
        interval.value = String(minutes / Number(unit.value));
        id("refresh-zone").textContent = current.zone;
        remove.hidden = !task;
        showMessage(task ? "" : "选择选区后自动保存");
    }

    /** @param {object|null} task @returns {void} */
    function open(task = null) {
        const row = task ? savedCards.get(task.id) : {button: draftToggle, body: draftBody};
        if (busy || saving || switching || !ready || !S.isConnected() || !row) return;
        if (current && current.task?.id === task?.id) {
            current.expanded = !current.expanded;
        } else {
            if (current?.dirty && !window.confirm("当前修改尚未保存。仍要切换任务吗？")) return;
            autosave.cancel();
            current = {task, revision, expanded: true, dirty: false, zone: browserZone,
                schedule: task ? schedules[task.id] : undefined};
            row.body.append(form);
            formHost = row.body;
            kindDisclosure.setExpanded(false);
            experimentsExpanded = false;
            fillForm(task);
        }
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
        for (const region of resources.regions) {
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

    /** @param {string} value @param {boolean} [error] @returns {void} */
    function showMessage(value, error = false) {
        message.hidden = !value;
        message.textContent = value;
        message.classList.toggle("error", error);
    }

    /** @returns {Promise<void>} */
    async function save() {
        if (!current?.dirty || busy || loading || saving || switching || !S.isConnected()) return;
        const version = editVersion;
        const previousRevision = revision;
        try {
            const taskId = current.task?.id;
            if (!selection.length) throw new Error("请选择刷新选区");
            if (mode.value === "DAILY" && !time.value) throw new Error("请输入每天触发时间");
            if (mode.value === "INTERVAL" && interval.validity?.valid === false) {
                throw new Error("请输入有效的正整数时间间隔");
            }
            const payload = {
                schedule: schedulePayload({
                    mode: mode.value,
                    time: time.value,
                    zoneId: current.zone,
                    intervalMinutes: Number(interval.value) * Number(unit.value)
                }),
                steps: [{
                    ...(taskId ? {id: current.task.steps[0].id} : {}),
                    moduleId,
                    parameters: parameters({
                        targetRefs: selection,
                        kinds: Object.fromEntries(kinds.map((input) =>
                            [input.dataset.refreshKind, input.checked])),
                        categoryStorageOnlyEnabled: categoryStorage.checked,
                        ...Object.fromEntries(experiments.map(([key]) =>
                            [key, experimentControls[key].checked]))
                    })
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
            showMessage("正在自动保存…");
            const response = taskId
                ? await Autosave.write(`${endpoint}/${taskId}`, "PUT", payload,
                    () => Autosave.latestRevision(endpoint,
                        {task: current.task, schedule: current.schedule},
                        (latest) => ({task: latest.tasks.find((task) => task.id === taskId),
                            schedule: latest.schedules[taskId]})))
                : await Autosave.write(endpoint, "POST", payload);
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
            showMessage(current.dirty ? "未保存修改" : "已自动保存");
        } catch (error) {
            showMessage(error.message, true);
        } finally {
            saving = false;
            controls();
            if (current?.dirty) autosave.schedule();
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

    add.addEventListener("click", () => {
        if (current?.task === null && current.expanded) {
            draftToggle.focus();
        } else {
            open();
        }
    });
    draftToggle.addEventListener("click", () => open());
    remove.addEventListener("click", () => void deleteTask());
    target.addEventListener("input", () => {
        selection = selectionOrder(selection,
            Array.from(target.selectedOptions, option => option.value));
    });
    experimentToggle.addEventListener("click", () => {
        if (!window.StowlingTaskDebugMode?.enabled()) return;
        experimentsExpanded = !experimentsExpanded;
        controls();
    });
    document.addEventListener("stowling:task-debug-mode-changed", controls);
    form.addEventListener("input", () => {
        if (!current) return;
        editVersion += 1;
        current.dirty = true;
        showMessage("未保存修改");
        controls();
        autosave.schedule();
    });
    form.addEventListener("submit", (event) => {
        event.preventDefault();
        void autosave.flush();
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
    });
    document.addEventListener("stowling:task-switch-changed", ({detail}) => {
        if (revision === detail.previousRevision) revision = detail.revision;
        if (current?.revision === detail.previousRevision) current.revision = detail.revision;
    });
    document.addEventListener("stowling:refresh-task-status", (event) => {
        nextTimes = new Map(event.detail.triggers.filter((trigger) => trigger.type === "SCHEDULED")
            .map((trigger) => [trigger.targetTaskId, trigger.nextAt]));
        runStates = new Map(event.detail.pending.map((run) => [run.taskId, run.state]));
        renderNextTimes();
        controls();
    });
    S.onConnected(load);
})();
