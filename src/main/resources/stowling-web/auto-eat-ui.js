(() => {
    "use strict";

    const S = window.Stowling;
    const Settings = window.StowlingSettings;
    const Autosave = window.StowlingTaskAutosave;
    const Drafts = window.StowlingTaskDrafts;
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
    const coordinate = $("auto-eat-coordinate");
    const sourceKind = $("auto-eat-source");
    const zone = $("auto-eat-zone");
    const range = $("auto-eat-range");
    const food = $("auto-eat-food");
    const foodRow = $("auto-eat-food-row");
    const foodTrigger = $("auto-eat-food-trigger");
    const foodIcon = $("auto-eat-food-icon");
    const foodLabel = $("auto-eat-food-label");
    const foodDrawer = $("auto-eat-food-drawer");
    const foodSearch = $("auto-eat-food-search");
    const foodCount = $("auto-eat-food-count");
    const foodList = $("auto-eat-food-list");
    const foodNote = $("auto-eat-food-note");
    const foods = new Map();
    const foodNames = new Map();
    let foodDrawerOpen = false;
    let foodIconModel = "";
    let zones = [];
    let resourceDirectory = {coordinates: [], regions: [], categoryZones: [], catalog: {}};
    let loadingFoods = false;
    const message = $("auto-eat-message");
    const selects = window.StowlingTaskSelect.create(form);
    const flow = window.StowlingTaskFlow?.create($("auto-eat-flow-section"), {
        initialStep: "trigger",
        hasSkippable: true,
        onStepChange: () => {
            closeFoodDrawer(false);
            selects?.refresh(true);
        },
        onReset(key) {
            if (!editor || locked() || !canEdit()) return;
            if (key === "refill") {
                source.checked = false;
                refillExpanded = false;
            } else if (key === "schedule") {
                $("auto-eat-special").value = "true";
            } else {
                return;
            }
            editVersion += 1;
            editor.dirty = true;
            page.changed();
            updateControls();
        }
    });
    const rows = new Map();
    let formHost = draftBody;
    let tasks = [];
    let coordinates = [];
    let recentRuns = [];
    let revision = "";
    /** @type {{id: string|null, revision: string, expanded: boolean, dirty: boolean,
     * original: object|null} | null} */
    let editor = null;
    let ready = false;
    let loading = false;
    let busy = false;
    let saving = false;
    let switching = false;
    let editVersion = 0;
    let pendingSwitch = null;
    let refillExpanded = false;
    const autosave = Autosave.create(form, () => save(false),
        () => loading || busy || saving || switching);
    const page = window.StowlingTaskEditor.create({
        source: "auto-eat", form, message,
        draftToggle, autosave, problem,
        expanded: () => editor?.expanded,
        collapse() {
            closeFoodDrawer(false);
            editor.expanded = false;
            updateControls();
        }
    });

    function foodError() {
        if (!selectedFood()) return "请从列表选择食物，或输入完整物品 ID";
        if (source.checked) {
            if (sourceKind.value === "zone" && !zone.value) return "请选择分类区";
            if (sourceKind.value === "range" && !range?.value) return "请选择区域、仓库或文件夹";
            if (sourceKind.value === "coordinate" && !coordinate.value) return "请选择食物箱坐标";
        }
        return form.checkValidity() ? "" : "请填写有效的食物和进食设置";
    }

    function problem(reason) {
        const text = reason || foodError();
        const invalid = form.querySelector(":invalid:not(fieldset)");
        const activeSource = sourceKind.value === "zone" ? zone
            : sourceKind.value === "range" ? range : coordinate;
        const located = page.locate(text, [
            [/分类区|食物箱|食物来源|区域|仓库|文件夹/, activeSource],
            [/间隔/, "auto-eat-interval"], [/阈值|饱食度/, "auto-eat-threshold"],
            [/补给数量|拿取数量/, "auto-eat-refill-count"],
            [/有效的食物和进食设置/, invalid], [/食物/, "auto-eat-food-trigger"]
        ]);
        if (located?.[0]) {
            flow?.revealField(located[0]);
            updateControls();
        }
        return located;
    }

    /** @returns {boolean} */
    function unavailable() {
        return (loading && !ready) || busy || !revision || !S.isConnected();
    }

    /** @returns {boolean} */
    function locked() {
        return loading || busy || saving || switching || !revision || !S.isConnected();
    }

    const canView = () => (typeof S.canViewTask === "function" ? S.canViewTask("auto_eat") : true);
    const canRun = () => (typeof S.canRunTask === "function" ? S.canRunTask("auto_eat") : true);
    const canEdit = () => (typeof S.canEditTask === "function" ? S.canEditTask("auto_eat") : true);
    const isAdmin = () => (typeof S.canManageRuntime === "function" ? S.canManageRuntime() : true);

    /** @param {object} run @returns {number} */
    function runTimestamp(run) {
        const value = Date.parse(String(run?.updatedAt || run?.startedAt || ""));
        return Number.isNaN(value) ? 0 : value;
    }

    /** @param {string} id @returns {object | null} */
    function latestRunFor(id) {
        let best = null;
        let bestTime = -1;
        for (const run of recentRuns) {
            if (!run || run.taskId !== id || run.state === "QUEUED") continue;
            const time = runTimestamp(run);
            if (!best || time >= bestTime) {
                best = run;
                bestTime = time;
            }
        }
        return best;
    }

    /** @param {object} run @returns {string} */
    function eatResultLabel(run) {
        const clean = String(run?.message || "")
            .replace(/^第 [\d.]+ 步（[^）]+）执行失败[:：]\s*/, "")
            .trim();
        switch (run?.state) {
            case "RUNNING":
                return clean || "进食中";
            case "WAITING":
                return clean || "等待中";
            case "INTERRUPTING":
                return "正在停止";
            case "INTERRUPTION_FAILED":
                return clean ? `停止失败：${clean}` : "停止失败";
            case "SUCCEEDED":
                return clean || "已进食";
            case "CANCELLED":
                return clean || "已取消";
            case "FAILED":
                return clean ? `进食失败：${clean}` : "进食失败";
            case "SKIPPED":
                return clean || "已跳过";
            case "PREEMPTED":
                return clean || "已中断";
            default:
                return clean;
        }
    }

    /** @returns {void} */
    function updateControls() {
        const disabled = unavailable();
        const editAllowed = canEdit();
        const runAllowed = canRun();
        const admin = isAdmin();
        const isDraft = editor?.id === null;
        const selectedRow = editor?.id ? rows.get(editor.id) : null;
        const editingRunning = !admin && Boolean(selectedRow?.enabled);
        newTask.hidden = !editAllowed;
        newTask.disabled = disabled || !editAllowed;
        fields.disabled = disabled || !editAllowed;
        if (foodTrigger) {
            foodTrigger.disabled = disabled || !editAllowed;
            if (foodTrigger.disabled && foodDrawerOpen) closeFoodDrawer(false);
        }
        remove.hidden = editor?.id === null || !editAllowed;
        remove.disabled = disabled || !editAllowed || editingRunning;
        updateSource();
        if (flow) {
            const thresholdEl = $("auto-eat-threshold");
            const intervalEl = $("auto-eat-interval");
            const triggerValid = thresholdEl?.validity?.valid !== false
                && intervalEl?.validity?.valid !== false
                && String(thresholdEl?.value ?? "").trim() !== ""
                && String(intervalEl?.value ?? "").trim() !== "";
            const foodId = selectedFood();
            const foodLabel = foodId ? (foods.get(foodId) || foodId.replace(/^minecraft:/, "")) : "";
            const stopWhenFullEl = $("auto-eat-stop-when-full");
            const stopModeLabel = stopWhenFullEl?.value === "false" ? "吃一口停" : "吃饱停";
            const refillOn = source.checked;
            const activeLocSelect = sourceKind.value === "zone" ? zone
                : sourceKind.value === "range" ? range : coordinate;
            const chosenLoc = activeLocSelect?.selectedOptions?.[0]
                || Array.from(activeLocSelect?.options || []).find(opt => opt.value === activeLocSelect?.value);
            const locName = activeLocSelect?.value
                ? String(chosenLoc?.dataset?.cleanLabel || chosenLoc?.textContent || "")
                    .replace(/\s*·\s*-?\d+,\s*-?\d+,\s*-?\d+$/, "").trim()
                : "";
            const countValid = refillCount?.validity?.valid !== false && String(refillCount?.value ?? "").trim() !== "";
            const refillMissing = refillOn && (!locName || !countValid);
            const specialOff = $("auto-eat-special")?.value === "false";
            flow.render([
                {
                    key: "trigger", idx: "01", name: "触发条件",
                    state: triggerValid ? "active" : "missing",
                    tag: triggerValid ? "必选" : "待填",
                    tagClass: triggerValid ? "is-req" : "is-miss",
                    val: triggerValid
                        ? `饱食 ≤ ${thresholdEl.value} · 每 ${intervalEl.value} 秒`
                        : "请检查阈值与间隔"
                },
                {
                    key: "food", idx: "02", name: "选择食物",
                    state: foodId ? "active" : "missing",
                    tag: foodId ? "必选" : "待填",
                    tagClass: foodId ? "is-req" : "is-miss",
                    val: foodLabel ? `${foodLabel} · ${stopModeLabel}` : "请选择食物"
                },
                {
                    key: "refill", idx: "03", name: "自动补给", optional: true,
                    state: !refillOn ? "skip" : refillMissing ? "missing" : "active",
                    tag: !refillOn ? "跳过" : refillMissing ? "待填" : "生效",
                    tagClass: !refillOn ? "is-skip" : refillMissing ? "is-miss" : "is-req",
                    val: !refillOn ? "默认跳过 · 仅吃随身"
                        : refillMissing ? "请选择补给位置"
                        : `${locName} · ${refillCount.value} 个`,
                    canReset: refillOn,
                    resetLabel: "恢复跳过"
                },
                {
                    key: "schedule", idx: "04", name: "排队调度",
                    state: specialOff ? "active" : "default",
                    tag: specialOff ? "生效" : "默认",
                    tagClass: specialOff ? "is-req" : "is-skip",
                    val: specialOff ? "普通排队 · 不让位" : "优先插队 · 吃完恢复",
                    canReset: specialOff,
                    resetLabel: "恢复默认",
                    dashedIncoming: true
                }
            ]);
        }
        draftToggle.disabled = disabled;
        draft.hidden = !isDraft;
        page.disclose(draftToggle, draftBody, isDraft && editor.expanded, "自动进食",
            isDraft ? (editor?.localDraftId || "") : "");
        for (const [id, row] of rows) {
            const selected = editor?.id === id;
            const pending = pendingSwitch?.id === id;
            const stopBlocked = row.enabled && !admin;
            row.button.disabled = disabled;
            row.listening.disabled = disabled || pending || (selected && editor.dirty)
                || (!row.enabled && !runAllowed) || stopBlocked;
            row.listening.checked = pending ? pendingSwitch.enabled : row.enabled;
            row.listening.setAttribute("aria-busy", String(pending));
            row.listening.title = stopBlocked ? "仅管理员可停止正在运行的任务"
                : !row.enabled && !runAllowed ? "当前账号仅有查看权限"
                : selected && editor.dirty ? "修改保存后可切换监听"
                : row.listening.checked ? "停止饱食度监听" : "开始饱食度监听";
            page.disclose(row.button, row.body, selected && editor.expanded, row.name);
            row.status.textContent = selected && editor.dirty
                ? "未保存修改"
                : row.enabled ? "监听中" : "已暂停";
            const lastRun = latestRunFor(id);
            const resultText = lastRun ? eatResultLabel(lastRun) : "";
            row.result.hidden = !resultText;
            if (row.result.textContent !== resultText) {
                row.result.textContent = resultText;
            }
        }
    }

    /** @returns {void} */
    function notifyTaskCount() {
        document.dispatchEvent(new CustomEvent("stowling:auto-eat-task-count", {
            detail: {count: tasks.length, draftActive: editor?.id === null}
        }));
    }

    /** @returns {SVGElement} */
    function eatTaskIcon() {
        const ns = "http://www.w3.org/2000/svg";
        const svg = document.createElementNS(ns, "svg");
        for (const [key, value] of Object.entries({width: "32", height: "32",
            viewBox: "0 0 32 32", fill: "none", stroke: "currentColor",
            "stroke-width": "1.65", "stroke-linecap": "round", "stroke-linejoin": "round",
            "aria-hidden": "true"})) {
            svg.setAttribute(key, value);
        }
        for (const [fill, d] of [
            ["var(--tile-top)",
                "M16 10.5c-2.2-1.8-6.5-1.6-8.4 1.6-2 3.3-1.2 9.4 2.1 13.4"
                + " 1.5 1.8 3.6 2.2 5.3 1.2a2 2 0 0 1 2 0c1.7 1 3.8.6 5.3-1.2"
                + " 3.3-4 4.1-10.1 2.1-13.4-1.9-3.2-6.2-3.4-8.4-1.6Z"],
            ["var(--tile-left)", "M16.5 9.2c.6-3 3.2-4.8 6-4.7-.1 2.8-2 5-5 5.2"],
            ["", "M16 10.5c-.2-2.4-1.2-4.5-2.8-5.5"],
            ["", "M10.8 14.2c-.8 1.5-.9 3.6-.3 5.2"]
        ]) {
            const path = document.createElementNS(ns, "path");
            if (fill) path.setAttribute("fill", fill);
            path.setAttribute("d", d);
            svg.append(path);
        }
        return svg;
    }

    /** @returns {void} */
    function renderTasks() {
        const keep = new Set(tasks.map((task) => task.id));
        for (const [id, row] of [...rows.entries()]) {
            if (keep.has(id)) continue;
            if (formHost === row.body) {
                draftBody.append(form);
                formHost = draftBody;
            }
            rows.delete(id);
        }
        const ordered = [];
        let targetHost = draftBody;
        for (const task of tasks) {
            const settings = task.settings;
            let row = rows.get(task.id);
            if (!row) {
                const card = S.element("article", "pickup-task-module auto-eat-task-module");
                card.dataset.taskId = task.id;
                const button = S.element("button", "pickup-task-expand");
                button.type = "button";
                const body = S.element("div", "pickup-task-body");
                body.id = `auto-eat-task-body-${task.id}`;
                void Settings.reveal(body, editor?.id === task.id && editor.expanded);
                button.setAttribute("aria-controls", body.id);
                button.append(icon("m6 9 6 6 6-6"));
                const title = S.element("h3", "pickup-task-title");
                const titleText = S.element("span", "", settings.name);
                title.append(eatTaskIcon(), titleText);
                const state = S.element("span", "visually-hidden");
                state.id = `auto-eat-task-status-${task.id}`;
                state.setAttribute("role", "status");
                state.setAttribute("aria-live", "polite");
                button.addEventListener("click", () => {
                    selectTask(tasks.find((item) => item.id === task.id));
                });
                const header = S.element("div", "pickup-task-header");
                const listening = Settings.switchControl(
                    document.createElement("input"), `监听任务：${settings.name}`
                );
                listening.setAttribute("aria-describedby", state.id);
                listening.addEventListener("change", () => {
                    void setListening(task.id, listening.checked);
                });
                header.append(title, button, listening);
                const result = S.element("p", "move-task-result");
                result.setAttribute("role", "status");
                result.hidden = true;
                card.append(header, result, body, state);
                row = {card, result, titleText, button, body, status: state, listening,
                    name: settings.name, enabled: settings.enabled, settings};
                rows.set(task.id, row);
            } else {
                row.name = settings.name;
                row.enabled = settings.enabled;
                row.settings = settings;
                row.titleText.textContent = settings.name;
                row.listening.setAttribute("aria-label", `监听任务：${settings.name}`);
            }
            if (editor?.id === task.id) {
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
        if (!canView()) {
            tasks = [];
            ready = true;
            list.hidden = true;
            draft.hidden = true;
            newTask.hidden = true;
            status.hidden = true;
            renderTasks();
            updateControls();
            return;
        }
        list.hidden = false;
        if (loading || busy || saving || switching || !S.isConnected()) return;
        loading = true;
        if (!ready) updateControls();
        try {
            const [response, points, areas] = await Promise.all([
                S.request(endpoint),
                window.StowlingResourcePicker?.load() ?? S.request("/v1/coordinates"),
                window.StowlingResourcePicker?.load() ?? S.request("/v1/category-zones")
            ]);
            resourceDirectory = {
                coordinates: points.coordinates || [],
                regions: points.regions || areas.regions || [],
                categoryZones: areas.categoryZones || points.categoryZones || [],
                catalog: points.catalog || areas.catalog || {}
            };
            zones = resourceDirectory.categoryZones;
            revision = response.revision;
            tasks = response.items;
            coordinates = resourceDirectory.coordinates;
            ready = true;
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
            ready = false;
            status.textContent = "读取自动进食任务失败，请刷新重试。";
            status.hidden = false;
            S.handleError(error, "读取自动进食任务失败");
        } finally {
            loading = false;
            updateControls();
        }
    }

    async function loadFoods() {
        if (foods.size || loadingFoods) return;
        loadingFoods = true;
        try {
            const entries = await S.request("/v1/auto-eat-foods");
            for (const {id, name} of entries) {
                foods.set(id, name);
                // Duplicate translations must be disambiguated by the full ID.
                foodNames.set(name, foodNames.has(name) ? null : id);
            }
            describeFood();
            if (editor?.dirty) autosave.schedule();
        } catch {
            foodNote.textContent = "食物目录暂不可用，请输入完整物品 ID。";
        } finally {
            loadingFoods = false;
        }
    }

    function selectedFood() {
        const value = food.value.trim();
        if (foodNames.has(value)) return foodNames.get(value);
        const id = value.toLowerCase();
        if (foods.has("minecraft:" + id)) return "minecraft:" + id;
        return /^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(id) ? id : null;
    }

    function parseCustomFoodId(raw) {
        const id = String(raw ?? "").trim().toLowerCase();
        if (!id) return null;
        if (foods.has("minecraft:" + id)) return "minecraft:" + id;
        return /^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(id) ? id : null;
    }

    function applyFoodIcon(img, model) {
        if (!img) return;
        img.hidden = true;
        img.removeAttribute("src");
        if (!model || typeof S.itemIcon !== "function") return;
        img.dataset.model = model;
        void S.itemIcon(model).then(source => {
            if (img.dataset.model !== model || !source) return;
            img.src = source;
            img.hidden = false;
        });
    }

    function renderFoodList() {
        if (!foodList) return;
        const currentId = selectedFood();
        const rawQuery = foodSearch ? foodSearch.value.trim() : "";
        const query = rawQuery.toLowerCase();
        const matches = [];
        for (const [key, name] of foods) {
            if (!query || name.toLowerCase().includes(query) || key.toLowerCase().includes(query)) {
                matches.push({id: key, name, duplicate: foodNames.get(name) === null});
            }
        }
        const customId = rawQuery ? parseCustomFoodId(rawQuery) : null;
        const showCustom = Boolean(customId && !foods.has(customId));
        if (foodCount) {
            foodCount.textContent = matches.length
                ? (query ? `找到 ${matches.length} 种` : `共 ${matches.length} 种食物`)
                : (showCustom ? "自定义物品 ID" : "无匹配食物");
        }
        const nodes = [];
        if (showCustom) {
            const button = S.element("button", "food-pill");
            button.type = "button";
            button.role = "option";
            button.dataset.foodId = customId;
            button.setAttribute("aria-selected", String(currentId === customId));
            const title = S.element("span", "", `使用自定义：${customId}`);
            button.append(title);
            button.addEventListener("click", () => chooseFood(customId));
            nodes.push(button);
        }
        for (const entry of matches) {
            const button = S.element("button", "food-pill");
            button.type = "button";
            button.role = "option";
            button.dataset.foodId = entry.id;
            button.title = `${entry.name} · ${entry.id}`;
            button.setAttribute("aria-selected", String(currentId === entry.id));
            if (typeof S.itemIcon === "function") {
                const iconEl = document.createElement("img");
                iconEl.className = "food-picker-icon";
                iconEl.alt = "";
                iconEl.width = 18;
                iconEl.height = 18;
                iconEl.hidden = true;
                button.append(iconEl);
                applyFoodIcon(iconEl, entry.id);
            }
            button.append(S.element("span", "", entry.name));
            if (entry.duplicate || query.includes(":")) {
                button.append(S.element("span", "food-pill-meta", entry.id));
            }
            button.addEventListener("click", () => chooseFood(entry.id));
            nodes.push(button);
        }
        if (!nodes.length) {
            nodes.push(S.element("p", "food-picker-empty",
                "未找到匹配食物，可直接输入完整物品 ID（例如 minecraft:bread）"));
        }
        foodList.replaceChildren(...nodes);
    }

    function openFoodDrawer() {
        if (!foodDrawer || !foodTrigger || foodTrigger.disabled) return;
        foodDrawerOpen = true;
        foodDrawer.hidden = false;
        foodDrawer.inert = false;
        foodTrigger.setAttribute("aria-expanded", "true");
        foodRow?.classList.add("is-coord-drawer-open");
        if (foodSearch) foodSearch.value = "";
        void loadFoods();
        renderFoodList();
        foodSearch?.focus({preventScroll: true});
    }

    function closeFoodDrawer(restoreFocus = false) {
        if (!foodDrawerOpen || !foodDrawer || !foodTrigger) return;
        foodDrawerOpen = false;
        foodDrawer.hidden = true;
        foodDrawer.inert = true;
        foodTrigger.setAttribute("aria-expanded", "false");
        foodRow?.classList.remove("is-coord-drawer-open");
        if (restoreFocus) foodTrigger.focus({preventScroll: true});
    }

    function chooseFood(id) {
        if (!id) return;
        food.value = id;
        describeFood();
        closeFoodDrawer(true);
        food.dispatchEvent(new Event("input", {bubbles: true}));
    }

    function describeFood() {
        const id = selectedFood();
        const label = id ? (foods.get(id) || id.replace(/^minecraft:/, "")) : "请选择食物";
        if (foodLabel) {
            foodLabel.textContent = label;
            foodLabel.classList.toggle("is-placeholder", !id);
        }
        if (foodTrigger) {
            foodTrigger.title = id ? (foods.has(id) ? `${foods.get(id)} · ${id}` : id) : "请选择食物";
        }
        if (foodIcon && foodIconModel !== (id || "")) {
            foodIconModel = id || "";
            applyFoodIcon(foodIcon, foodIconModel);
        }
        foodNote.textContent = id && foods.has(id)
            ? `${foods.get(id)} · ${id}（仅食用背包里已锁定的该食物）`
            : id
                ? `${id}（仅食用背包里已锁定的该食物）`
                : "点击选择食物，仅食用背包里已锁定的该食物。";
        if (foodDrawerOpen) renderFoodList();
    }

    /** @returns {void} */
    function updateSource() {
        const enabled = source.checked;
        const switchRow = source.closest?.(".auto-eat-switch-row");
        if (switchRow) switchRow.dataset.enabled = String(enabled);
        const kind = sourceKind.value;
        const fromZone = kind === "zone";
        const fromRange = kind === "range";
        const fromCoordinate = !fromZone && !fromRange;
        $("auto-eat-inventory-note").hidden = enabled;
        $("auto-eat-coordinate-field").hidden = !fromCoordinate;
        $("auto-eat-zone-field").hidden = !fromZone;
        if ($("auto-eat-range-field")) $("auto-eat-range-field").hidden = !fromRange;
        sourceKind.disabled = !enabled;
        coordinate.required = enabled && fromCoordinate;
        coordinate.disabled = !coordinate.required;
        zone.required = enabled && fromZone;
        zone.disabled = !zone.required;
        if (range) {
            range.required = enabled && fromRange;
            range.disabled = !range.required;
        }
        refillCount.disabled = !enabled;
        refillToggle.hidden = !enabled;
        refillToggle.disabled = !enabled || unavailable();
        refillToggle.setAttribute("aria-label", enabled && refillExpanded
            ? "收起自动补给设置" : "展开自动补给设置");
        const chestBox = $("auto-eat-chest-settings");
        const chestOpen = enabled;
        if (chestBox) {
            chestBox.inert = !chestOpen;
            void Settings.reveal(chestBox, chestOpen, {instant: true});
        }
        selects.refresh(true);
    }

    /**
     * @param {object} [settings]
     * @returns {void}
     */
    function fillForm(settings) {
        food.value = settings?.foodItemId ?? "minecraft:bread";
        describeFood();
        void loadFoods();
        $("auto-eat-threshold").value = settings?.foodLevelThreshold ?? 18;
        $("auto-eat-interval").value = settings?.intervalSeconds ?? 60;
        if ($("auto-eat-stop-when-full")) {
            $("auto-eat-stop-when-full").value = String(settings?.stopWhenFull !== false);
        }
        $("auto-eat-special").value = String(settings?.special !== false);
        const rawSourceRef = String(settings?.sourceRef || "").trim();
        let initialKind = "coordinate";
        let initialCoordId = settings?.coordinateId ?? "";
        let initialZoneId = settings?.categoryZoneId ?? "";
        let initialRangeRef = "";
        if (rawSourceRef.startsWith("coordinate:")) {
            initialKind = "coordinate";
            initialCoordId = rawSourceRef.slice("coordinate:".length);
            initialZoneId = "";
        } else if (rawSourceRef.startsWith("category-zone:")) {
            initialKind = "zone";
            initialZoneId = rawSourceRef.slice("category-zone:".length);
            initialCoordId = "";
        } else if (rawSourceRef.startsWith("region:") || rawSourceRef.startsWith("warehouse:")
                || rawSourceRef.startsWith("folder:")) {
            initialKind = "range";
            initialRangeRef = rawSourceRef;
            initialCoordId = "";
            initialZoneId = "";
        } else if (settings?.categoryZoneId) {
            initialKind = "zone";
        }
        source.checked = settings?.autoRefill
            ?? Boolean(rawSourceRef || settings?.coordinateId || settings?.categoryZoneId);
        sourceKind.value = initialKind;
        zone.replaceChildren(new Option("请选择分类区", ""));
        for (const area of zones) zone.append(new Option(area.name, area.id));
        if (initialZoneId && !zones.some(area => area.id === initialZoneId)) {
            const missing = new Option("原分类区已不存在，请重新选择", initialZoneId);
            missing.disabled = true;
            zone.append(missing);
        }
        zone.value = initialZoneId;
        window.StowlingResourcePicker?.group(zone, "category-zone", "category-zones", false);
        if (range) {
            const rangeChoices = new Map();
            for (const {value, label} of window.StowlingResourcePicker?.folderOptions?.(
                    resourceDirectory, ["category-zone", "region", "warehouse"]) || []) {
                rangeChoices.set(value, label);
            }
            for (const warehouse of resourceDirectory.catalog?.warehouses || []) {
                rangeChoices.set("warehouse:" + warehouse.id, "储存区 · " + warehouse.name);
            }
            for (const region of resourceDirectory.regions || []) {
                rangeChoices.set("region:" + region.id, "区域 · " + region.name);
            }
            range.replaceChildren(new Option("请选择区域、仓库或文件夹", ""));
            for (const [value, label] of rangeChoices) range.append(new Option(label, value));
            if (initialRangeRef && !rangeChoices.has(initialRangeRef)) {
                const missing = new Option("原食物来源已不存在，请重新选择", initialRangeRef);
                missing.disabled = true;
                range.append(missing);
            }
            range.value = initialRangeRef;
            window.StowlingResourcePicker?.group(range, undefined, "regions", false);
        }
        refillCount.value = settings?.refillCount ?? 64;
        refillExpanded = source.checked;
        coordinate.replaceChildren(new Option("请选择食物箱所在方块", ""));
        for (const point of coordinates) {
            coordinate.append(new Option(
                `${point.name} · ${point.x}, ${point.y}, ${point.z}`, point.id));
        }
        if (initialCoordId
                && !coordinates.some((point) => point.id === initialCoordId)) {
            const missing = new Option("原食物箱坐标已不存在，请重新选择", initialCoordId);
            missing.disabled = true;
            coordinate.append(missing);
        }
        coordinate.value = initialCoordId;
        window.StowlingResourcePicker?.group(coordinate, "coordinate", "coordinate-points", false);
        flow?.resetView(!selectedFood() ? "food" : "trigger");
        updateSource();
        remove.hidden = editor.id === null;
        page.showMessage("");
    }

    /**
     * @param {object | null} [task]
     * @returns {void}
     */
    function selectTask(task = null) {
        if (locked()) return;
        const id = task?.id ?? null;
        const row = id ? rows.get(id) : {button: draftToggle, body: draftBody};
        if (editor?.id === id) {
            editor.expanded = id === null || !editor.expanded;
        } else {
            if (!page.switchDraft(editor?.dirty, Boolean(editor?.localDraftId && Drafts?.get(editor.localDraftId)))) return;
            editor = {id, revision, expanded: true, dirty: !task, original: task,
                localDraftId: task ? "" : (Drafts?.newId("auto-eat") || "")};
            fillForm(task?.settings);
            row.body.append(form);
            formHost = row.body;
            if (!task) {
                page.showMessage("等待自动保存…");
                autosave.schedule();
            }
        }
        if (editor.expanded) page.claim();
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
        if (!row || row.listening.disabled || locked()) {
            updateControls();
            return;
        }
        const previousRevision = revision;
        const retainFocus = document.activeElement === row.listening;
        pendingSwitch = {id, enabled};
        switching = true;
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
            if (enabled) page.startFailed(row.listening, error);
            S.handleError(error, "切换自动进食监听失败");
        } finally {
            switching = false;
            pendingSwitch = null;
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
        if (locked() || !editor || (!deleting && !editor.dirty)) return;
        const id = editor.id;
        const previousRevision = revision;
        const version = editVersion;
        const method = deleting ? "DELETE" : id ? "PUT" : "POST";
        const path = id ? `${endpoint}/${encodeURIComponent(id)}` : endpoint;
        const body = {revision: editor.revision};
        if (!deleting) {
            const selectedSourceRef = sourceKind.value === "coordinate"
                ? (coordinate.value ? "coordinate:" + coordinate.value : null)
                : sourceKind.value === "zone"
                    ? (zone.value ? "category-zone:" + zone.value : null)
                    : (range?.value || null);
            Object.assign(body, {
                foodItemId: selectedFood(),
                sourceRef: selectedSourceRef,
                coordinateId: sourceKind.value === "coordinate" ? coordinate.value || null : null,
                categoryZoneId: sourceKind.value === "zone" ? zone.value || null : null,
                foodLevelThreshold: $("auto-eat-threshold").valueAsNumber,
                intervalSeconds: $("auto-eat-interval").valueAsNumber,
                special: $("auto-eat-special").value === "true",
                stopWhenFull: $("auto-eat-stop-when-full")
                    ? $("auto-eat-stop-when-full").value === "true" : true,
                autoRefill: source.checked,
                refillCount: refillCount.valueAsNumber
            });
            const error = foodError();
            if (error) return page.showMessage(error, true);
        }
        if (deleting) {
            busy = true;
            updateControls();
        } else {
            saving = true;
        }
        page.showMessage(deleting ? "" : "正在自动保存…");
        let focusTarget;
        try {
            const response = await Autosave.write(path, method, body, deleting ? undefined
                : () => Autosave.latestRevision(endpoint, editor.original,
                    id ? (latest) => latest.items.find((task) => task.id === id) : undefined));
            revision = response.revision;
            tasks = response.items;
            const saved = tasks.find((task) => task.id === response.taskId);
            if (editor?.localDraftId && !deleting && saved) {
                Drafts?.remove(editor.localDraftId);
            }
            const stillDirty = !deleting && editVersion !== version;
            editor = saved ? {id: saved.id, revision, expanded: editor.expanded, dirty: stillDirty,
                original: saved, localDraftId: ""} : null;
            if (saved) {
                remove.hidden = false;
                page.showMessage(stillDirty ? "未保存修改" : "已自动保存");
            }
            renderTasks();
            if (deleting) focusTarget = newTask;
            const detail = !deleting && id
                ? {source: "auto-eat", action: "update", previousRevision, revision} : null;
            document.dispatchEvent(detail
                ? new CustomEvent("stowling:auto-eat-tasks-changed", {detail})
                : new Event("stowling:auto-eat-tasks-changed"));
            document.dispatchEvent(detail
                ? new CustomEvent("stowling:tasks-changed", {detail})
                : new Event("stowling:tasks-changed"));
            if (deleting) S.showToast("已删除自动进食任务");
        } catch (error) {
            page.showMessage(String(error.message || error), true);
            S.handleError(error, deleting ? "删除自动进食任务失败" : "保存自动进食任务失败");
        } finally {
            busy = false;
            saving = false;
            updateControls();
            focusTarget?.focus();
        }
    }

    page.bindEntry(newTask, () => editor?.id === null, () => selectTask());
    draftToggle.addEventListener("click", () => {
        if (!editor) return;
        editor.expanded = !editor.expanded;
        if (editor.expanded) page.claim();
        updateControls();
    });
    food.addEventListener("input", describeFood);
    foodTrigger?.addEventListener("click", () => {
        if (foodDrawerOpen) closeFoodDrawer(false);
        else openFoodDrawer();
    });
    foodSearch?.addEventListener("input", (event) => {
        event.stopPropagation();
        renderFoodList();
    });
    foodSearch?.addEventListener("keydown", (event) => {
        if (event.key === "Escape") {
            event.preventDefault();
            closeFoodDrawer(true);
            return;
        }
        if (event.key === "Enter") {
            event.preventDefault();
            const options = foodList?.querySelectorAll("[role=option]") || [];
            if (options.length === 1) {
                chooseFood(options[0].dataset.foodId);
            } else {
                const customId = parseCustomFoodId(foodSearch.value);
                if (customId) chooseFood(customId);
                else if (options.length > 1) {
                    page.showMessage("请从列表选择食物，或输入完整物品 ID", true);
                }
            }
        }
    });
    document.addEventListener("pointerdown", (event) => {
        if (!foodDrawerOpen) return;
        const targetNode = event.target;
        if (foodTrigger?.contains(targetNode) || foodDrawer?.contains(targetNode)) return;
        closeFoodDrawer(false);
    }, window.Stowling?.pageEvents);
    form.addEventListener("input", (event) => {
        if (event.target === foodSearch) return;
        if (!editor) return;
        editVersion += 1;
        editor.dirty = true;
        if (editor.id === null && editor.localDraftId) {
            const err = foodError();
            if (err) {
                Drafts?.save({
                    id: editor.localDraftId,
                    type: "auto-eat",
                    name: "草稿 · 新建自动进食",
                    kindLabel: "自动进食",
                    missingText: err,
                    data: {
                        foodItemId: food.value,
                        foodLevelThreshold: $("auto-eat-threshold").value,
                        intervalSeconds: $("auto-eat-interval").value,
                        special: $("auto-eat-special").value === "true",
                        stopWhenFull: $("auto-eat-stop-when-full")
                            ? $("auto-eat-stop-when-full").value === "true" : true,
                        autoRefill: source.checked,
                        sourceKind: sourceKind.value,
                        coordinateId: coordinate.value,
                        categoryZoneId: zone.value,
                        rangeRef: range?.value || "",
                        refillCount: refillCount.value
                    }
                });
            }
        }
        page.changed();
        updateControls();
    });
    Drafts?.register("auto-eat", {
        open(saved, options = {}) {
            if (locked()) return;
            if (!page.switchDraft(editor?.dirty, Boolean(editor?.localDraftId && Drafts?.get(editor.localDraftId)))) return;
            editor = {id: null, revision, expanded: true, dirty: true, original: null, localDraftId: saved.id};
            const d = saved.data || {};
            fillForm({
                foodItemId: d.foodItemId ?? "",
                foodLevelThreshold: Number(d.foodLevelThreshold ?? 18),
                intervalSeconds: Number(d.intervalSeconds ?? 60),
                special: d.special !== false,
                stopWhenFull: d.stopWhenFull !== false,
                autoRefill: Boolean(d.autoRefill),
                sourceRef: d.sourceKind === "range" ? (d.rangeRef || null)
                    : d.sourceKind === "zone" ? (d.categoryZoneId ? "category-zone:" + d.categoryZoneId : null)
                    : (d.coordinateId ? "coordinate:" + d.coordinateId : null),
                coordinateId: d.sourceKind === "coordinate" ? (d.coordinateId || null) : null,
                categoryZoneId: d.sourceKind === "zone" ? (d.categoryZoneId || null) : null,
                refillCount: Number(d.refillCount ?? 64)
            });
            draftBody.append(form);
            formHost = draftBody;
            page.claim();
            updateControls();
            notifyTaskCount();
            const err = foodError();
            if (err) {
                page.showMessage(err, Boolean(options.locateMissing));
                if (options.locateMissing) problem(err);
            } else {
                page.changed();
            }
        },
        discard(id) {
            if (editor?.localDraftId === id) {
                editor = null;
                autosave.cancel();
                updateControls();
                notifyTaskCount();
            }
        }
    });
    source.addEventListener("change", () => {
        refillExpanded = source.checked;
        updateSource();
    });
    refillToggle.addEventListener("click", () => {
        refillExpanded = !refillExpanded;
        updateSource();
    });
    remove.addEventListener("click", () => {
        if (window.confirm("删除这个自动进食任务？")) void save(true);
    });
    $("refresh-move-tasks").addEventListener("click", () => void load());
    document.addEventListener("stowling:task-switch-changed", ({detail}) => {
        if (revision === detail.previousRevision) revision = detail.revision;
        if (editor?.revision === detail.previousRevision) editor.revision = detail.revision;
    }, window.Stowling?.pageEvents);
    /** @param {Event} event @returns {void} */
    function handleTasksChanged(event) {
        const detail = event?.detail;
        if (detail?.source === "auto-eat") return;
        if (detail?.action === "update") {
            if (revision === detail.previousRevision) revision = detail.revision;
            if (editor?.revision === detail.previousRevision) editor.revision = detail.revision;
            return;
        }
        if (!busy && !saving && !switching) void load();
    }

    document.addEventListener("stowling:task-runs-updated", ({detail}) => {
        recentRuns = Array.isArray(detail?.runs) ? detail.runs : [];
        updateControls();
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:auto-tasks-changed", handleTasksChanged, window.Stowling?.pageEvents);
    document.addEventListener("stowling:tasks-changed", handleTasksChanged, window.Stowling?.pageEvents);
    S.onConnected(load);
})();
