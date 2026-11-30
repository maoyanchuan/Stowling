(() => {
    "use strict";

    const S = window.Stowling;
    const Settings = window.StowlingSettings;
    const Autosave = window.StowlingTaskAutosave;
    const endpoint = "/v1/auto-eat-tasks";
    /** @param {string} id @returns {HTMLElement} */
    const $ = (id) => document.getElementById(id);
    const list = $("auto-eat-list");
    const status = $("auto-eat-status");
    const newTask = $("new-auto-eat");
    const draft = $("auto-eat-draft");
    const draftToggle = $("toggle-auto-eat-draft");
    const draftBody = $("auto-eat-draft-body");
    const form = $("auto-eat-form");
    const fields = form.querySelector("fieldset");
    const remove = $("delete-auto-eat");
    const source = Settings.switchControl($("auto-eat-refill"));
    const refillToggle = $("toggle-auto-eat-refill");
    const refillCount = $("auto-eat-refill-count");
    const preferInventory = Settings.switchControl($("auto-eat-prefer-inventory"));
    const experimentsRoot = $("auto-eat-experiments-settings");
    const experimentsToggle = $("auto-eat-experiments-toggle");
    const experimentsBody = $("auto-eat-experiments-body");
    const experimentsSummary = $("auto-eat-experiments-summary");
    const errorSkipCooldown = Settings.switchControl($("auto-eat-error-skip-cooldown"));
    const coordinate = $("auto-eat-coordinate");
    const message = $("auto-eat-message");
    const selects = window.StowlingTaskSelect.create(form);
    const rows = new Map();
    let tasks = [];
    let coordinates = [];
    let revision = "";
    /** @type {{id: string|null, revision: string, expanded: boolean, dirty: boolean,
     * original: object|null} | null} */
    let editor = null;
    let loading = false;
    let busy = false;
    let pendingSwitch = null;
    let refillExpanded = false;
    let experimentsExpanded = false;
    const autosave = Autosave.create(form, () => save(false), () => loading || busy);

    /** @returns {boolean} */
    function unavailable() {
        return loading || busy || !revision || !S.isConnected();
    }

    /**
     * @param {HTMLElement} button
     * @param {HTMLElement} body
     * @param {boolean} expanded
     * @returns {void}
     */
    function disclose(button, body, expanded) {
        button.setAttribute("aria-expanded", String(expanded));
        body.inert = !expanded;
        void Settings.reveal(body, expanded);
    }

    /** @returns {void} */
    function updateControls() {
        const disabled = unavailable();
        const isDraft = editor?.id === null;
        newTask.disabled = disabled;
        fields.disabled = disabled;
        draftToggle.disabled = disabled;
        draft.hidden = !isDraft;
        disclose(draftToggle, draftBody, isDraft && editor.expanded);
        draftToggle.setAttribute("aria-label", editor?.expanded
            ? "收起自动进食设置" : "展开自动进食设置");
        const showExperiments = window.StowlingTaskDebugMode?.enabled() === true;
        experimentsRoot.hidden = !showExperiments;
        experimentsRoot.inert = !showExperiments;
        const expExpanded = showExperiments && experimentsExpanded;
        experimentsToggle.disabled = disabled || !showExperiments;
        experimentsToggle.setAttribute("aria-label",
            `${expExpanded ? "收起" : "展开"}实验性设置`);
        disclose(experimentsToggle, experimentsBody, expExpanded);
        experimentsSummary.textContent = errorSkipCooldown.checked
            ? "已开启 1 项" : "未启用实验性设置";
        experimentsToggle.title = errorSkipCooldown.checked
            ? "报错跳过本次与阶梯冷却（task-error-skip-cooldown）" : "";
        for (const [id, row] of rows) {
            const selected = editor?.id === id;
            row.button.disabled = disabled;
            row.listening.disabled = disabled || (selected && editor.dirty);
            row.listening.checked = pendingSwitch?.id === id ? pendingSwitch.enabled : row.enabled;
            row.listening.title = selected && editor.dirty ? "修改保存后可切换监听"
                : row.listening.checked ? "停止饱食度监听" : "开始饱食度监听";
            row.button.setAttribute("aria-label", selected && editor.expanded
                ? `收起${row.name}设置` : `展开${row.name}设置`);
            disclose(row.button, row.body, selected && editor.expanded);
            row.status.textContent = selected && editor.dirty
                ? "未保存修改"
                : row.enabled ? "监听中" : "已暂停";
            const cooldownActive = selected
                ? errorSkipCooldown.checked : row.errorSkipCooldownEnabled;
            row.experimentStatus.textContent = cooldownActive
                ? "已启用实验性设置：报错跳过本次与阶梯冷却（task-error-skip-cooldown）" : "";
            row.experimentStatus.hidden = !cooldownActive;
        }
        updateSource();
    }

    /** @returns {void} */
    function notifyTaskCount() {
        document.dispatchEvent(new CustomEvent("stowling:auto-eat-task-count", {
            detail: {count: tasks.length, draftActive: editor?.id === null}
        }));
    }

    /** @returns {void} */
    function renderTasks() {
        draftBody.append(form);
        list.replaceChildren();
        rows.clear();
        for (const task of tasks) {
            const settings = task.settings;
            const row = S.element("article", "pickup-task-module auto-eat-task-module");
            row.dataset.taskId = task.id;
            const button = S.element("button", "pickup-task-expand");
            button.type = "button";
            const body = S.element("div", "pickup-task-body");
            body.id = `auto-eat-task-body-${task.id}`;
            void Settings.reveal(body, false);
            button.setAttribute("aria-controls", body.id);
            button.append(icon("m9 5 7 7-7 7"));
            const title = S.element("h3", "pickup-task-title", settings.name);
            title.prepend(icon("M4 3v5a3 3 0 0 0 6 0V3M7 3v18M20 3c-4 0-4 9 0 9V3v18"));
            const state = S.element("span", "visually-hidden");
            state.id = `auto-eat-task-status-${task.id}`;
            state.setAttribute("role", "status");
            state.setAttribute("aria-live", "polite");
            button.addEventListener("click", () => {
                selectTask(tasks.find((item) => item.id === task.id));
            });
            if (editor?.id === task.id) {
                body.append(form);
            }
            const header = S.element("div", "pickup-task-header");
            const listening = Settings.switchControl(
                document.createElement("input"), `监听任务：${settings.name}`
            );
            listening.setAttribute("aria-describedby", state.id);
            listening.addEventListener("change", () => {
                void setListening(task.id, listening.checked);
            });
            const experimentStatus = S.element("p", "task-experiment-active field-message");
            experimentStatus.setAttribute("role", "status");
            experimentStatus.hidden = true;
            header.append(title, button, listening);
            row.append(header, body, state, experimentStatus);
            list.append(row);
            rows.set(task.id, {button, body, status: state, listening, experimentStatus,
                name: settings.name, enabled: settings.enabled,
                errorSkipCooldownEnabled: Boolean(settings.errorSkipCooldownEnabled)});
        }
        updateControls();
        notifyTaskCount();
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

    /** @returns {Promise<void>} */
    async function load() {
        if (loading || busy || !S.isConnected()) return;
        loading = true;
        updateControls();
        try {
            const [response, points] = await Promise.all([
                S.request(endpoint),
                S.request("/v1/coordinates")
            ]);
            revision = response.revision;
            tasks = response.items;
            coordinates = points.coordinates;
            const selected = tasks.find((task) => task.id === editor?.id);
            if (editor?.id && !selected) {
                editor = null;
            } else if (editor && !editor.dirty) {
                editor.revision = revision;
                editor.original = selected || null;
                fillForm(selected?.settings);
            }
            status.hidden = true;
            renderTasks();
        } catch (error) {
            revision = "";
            status.textContent = "读取自动进食任务失败，请刷新重试。";
            status.hidden = false;
            S.handleError(error, "读取自动进食任务失败");
        } finally {
            loading = false;
            updateControls();
        }
    }

    /** @returns {void} */
    function updateSource() {
        const useChest = source.checked;
        $("auto-eat-inventory-note").hidden = useChest;
        coordinate.required = useChest;
        coordinate.disabled = !useChest;
        refillCount.disabled = !useChest;
        preferInventory.disabled = !useChest;
        refillToggle.hidden = !useChest;
        refillToggle.disabled = !useChest || unavailable();
        refillToggle.setAttribute("aria-label", useChest && refillExpanded
            ? "收起自动补给设置" : "展开自动补给设置");
        disclose(refillToggle, $("auto-eat-chest-settings"), useChest && refillExpanded);
        selects.refresh(true);
    }

    /**
     * @param {object} [settings]
     * @returns {void}
     */
    function fillForm(settings) {
        $("auto-eat-food").value = settings?.foodItemId ?? "minecraft:bread";
        $("auto-eat-threshold").value = settings?.foodLevelThreshold ?? 18;
        $("auto-eat-interval").value = settings?.intervalSeconds ?? 60;
        $("auto-eat-priority").value = settings?.priority ?? "URGENT";
        source.checked = settings?.autoRefill ?? Boolean(settings?.coordinateId);
        refillCount.value = settings?.refillCount ?? 64;
        preferInventory.checked = settings?.preferInventory ?? true;
        errorSkipCooldown.checked = Boolean(settings?.errorSkipCooldownEnabled);
        refillExpanded = source.checked;
        coordinate.replaceChildren(new Option("请选择食物箱所在方块", ""));
        for (const point of coordinates) {
            coordinate.append(new Option(
                `${point.name} · ${point.x}, ${point.y}, ${point.z}`, point.id));
        }
        if (settings?.coordinateId
                && !coordinates.some((point) => point.id === settings.coordinateId)) {
            const missing = new Option("原食物箱坐标已不存在，请重新选择", settings.coordinateId);
            missing.disabled = true;
            coordinate.append(missing);
        }
        coordinate.value = settings?.coordinateId ?? "";
        window.StowlingResourcePicker?.group(coordinate, "coordinate");
        updateSource();
        remove.hidden = editor.id === null;
        showMessage("");
    }

    /**
     * @param {object | null} [task]
     * @returns {void}
     */
    function selectTask(task = null) {
        if (unavailable()) return;
        const id = task?.id ?? null;
        const row = id ? rows.get(id) : {button: draftToggle, body: draftBody};
        if (editor?.id === id) {
            editor.expanded = id === null || !editor.expanded;
        } else {
            if (editor?.dirty && !window.confirm("当前修改尚未保存。仍要切换任务吗？")) return;
            autosave.cancel();
            editor = {id, revision, expanded: true, dirty: !task, original: task};
            experimentsExpanded = false;
            fillForm(task?.settings);
            row.body.append(form);
            if (!task) {
                message.textContent = "等待自动保存…";
                autosave.schedule();
            }
        }
        updateControls();
        notifyTaskCount();
        row.button.focus();
    }

    /**
     * @param {string} id
     * @param {boolean} enabled
     * @returns {Promise<void>}
     */
    async function setListening(id, enabled) {
        const row = rows.get(id);
        if (!row || row.listening.disabled || unavailable()) {
            updateControls();
            return;
        }
        const previousRevision = revision;
        const retainFocus = document.activeElement === row.listening;
        pendingSwitch = {id, enabled};
        busy = true;
        row.listening.setAttribute("aria-busy", "true");
        updateControls();
        try {
            const operation = enabled ? "start" : "stop";
            const response = await S.request(`${endpoint}/${encodeURIComponent(id)}/${operation}`, {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ revision: previousRevision })
            });
            const updated = response.items.find((task) => task.id === id);
            row.enabled = updated.settings.enabled;
            revision = response.revision;
            tasks = response.items;
            if (editor?.revision === previousRevision) {
                editor.revision = revision;
            }
            if (editor?.id === id) editor.original = updated;
            document.dispatchEvent(new CustomEvent("stowling:task-switch-changed", {
                detail: {previousRevision, revision}
            }));
            S.showToast(row.enabled ? "已开始饱食度监听" : "已停止饱食度监听");
        } catch (error) {
            S.handleError(error, "切换自动进食监听失败");
        } finally {
            busy = false;
            pendingSwitch = null;
            row.listening.removeAttribute("aria-busy");
            updateControls();
            if (retainFocus && document.activeElement === document.body) {
                row.listening.focus({preventScroll: true});
            }
        }
    }

    /**
     * @param {boolean} deleting
     * @returns {Promise<void>}
     */
    async function save(deleting) {
        if (unavailable() || !editor || (!deleting && !editor.dirty)) return;
        const id = editor.id;
        const method = deleting ? "DELETE" : id ? "PUT" : "POST";
        const path = id ? `${endpoint}/${encodeURIComponent(id)}` : endpoint;
        const body = {revision: editor.revision};
        if (!deleting) {
            Object.assign(body, {
                foodItemId: $("auto-eat-food").value.trim(),
                coordinateId: coordinate.value || null,
                foodLevelThreshold: $("auto-eat-threshold").valueAsNumber,
                intervalSeconds: $("auto-eat-interval").valueAsNumber,
                priority: $("auto-eat-priority").value,
                autoRefill: source.checked,
                refillCount: refillCount.valueAsNumber,
                preferInventory: preferInventory.checked,
                errorSkipCooldownEnabled: errorSkipCooldown.checked
            });
            if (!body.foodItemId || !form.checkValidity()) {
                showMessage("请填写有效的食物和进食设置", true);
                return;
            }
        }
        busy = true;
        updateControls();
        showMessage(deleting ? "" : "正在自动保存…");
        let focusTarget;
        try {
            const response = await Autosave.write(path, method, body, deleting ? undefined
                : () => Autosave.latestRevision(endpoint, editor.original,
                    id ? (latest) => latest.items.find((task) => task.id === id) : undefined));
            revision = response.revision;
            tasks = response.items;
            const saved = tasks.find((task) => task.id === response.taskId);
            editor = saved ? {id: saved.id, revision, expanded: editor.expanded, dirty: false,
                original: saved} : null;
            if (saved) {
                remove.hidden = false;
                showMessage("已自动保存");
            }
            renderTasks();
            if (deleting) focusTarget = newTask;
            document.dispatchEvent(new Event("stowling:auto-eat-tasks-changed"));
            document.dispatchEvent(new Event("stowling:tasks-changed"));
            if (deleting) S.showToast("已删除自动进食任务");
        } catch (error) {
            showMessage(String(error.message || error), true);
            S.handleError(error, deleting ? "删除自动进食任务失败" : "保存自动进食任务失败");
        } finally {
            busy = false;
            updateControls();
            focusTarget?.focus();
        }
    }

    /** @param {string} text @param {boolean} [error] @returns {void} */
    function showMessage(text, error = false) {
        message.textContent = text;
        message.classList.toggle("error", error);
    }

    newTask.addEventListener("click", () => selectTask());
    draftToggle.addEventListener("click", () => {
        editor.expanded = !editor.expanded;
        updateControls();
    });
    form.addEventListener("input", () => {
        if (!editor) return;
        editor.dirty = true;
        showMessage("未保存修改");
        updateControls();
        autosave.schedule();
    });
    source.addEventListener("change", () => {
        refillExpanded = source.checked;
        updateSource();
    });
    refillToggle.addEventListener("click", () => {
        refillExpanded = !refillExpanded;
        updateSource();
    });
    experimentsToggle.addEventListener("click", () => {
        if (window.StowlingTaskDebugMode?.enabled() !== true) return;
        experimentsExpanded = !experimentsExpanded;
        updateControls();
    });
    document.addEventListener("stowling:task-debug-mode-changed", updateControls);
    form.addEventListener("submit", (event) => {
        event.preventDefault();
        void autosave.flush();
    });
    remove.addEventListener("click", () => {
        if (window.confirm("删除这个自动进食任务？")) void save(true);
    });
    $("refresh-move-tasks").addEventListener("click", () => void load());
    document.addEventListener("stowling:task-switch-changed", ({detail}) => {
        if (revision === detail.previousRevision) revision = detail.revision;
        if (editor?.revision === detail.previousRevision) editor.revision = detail.revision;
    });
    document.addEventListener("stowling:auto-tasks-changed", () => void load());
    document.addEventListener("stowling:tasks-changed", () => {
        if (!busy) void load();
    });
    S.onConnected(load);
})();
