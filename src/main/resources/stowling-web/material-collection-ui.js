(() => {
    "use strict";

    const S = window.Stowling;
    const Settings = window.StowlingSettings;
    const Autosave = window.StowlingTaskAutosave;
    const endpoint = "/v1/tasks";
    const moduleId = "COLLECT_SCHEMATIC_MATERIALS";
    /** @param {string} id @returns {HTMLElement} */
    const byId = (id) => document.getElementById(id);
    const form = byId("material-task-form");
    const experiments = StowlingStorageExperiments.create(byId("material-storage-experiments"),
        StowlingStorageExperiments.fields("MATERIAL"));
    const draft = byId("material-editor");
    const draftToggle = byId("toggle-material-draft");
    const draftBody = byId("material-draft-body");
    const file = byId("material-file");
    const destination = byId("material-destination");
    const boxedDelivery = Settings.switchControl(byId("material-boxed-delivery"));
    const mixedBoxes = byId("material-mixed-boxes");
    const pureBoxes = byId("material-pure-boxes");
    const boxedOptions = byId("material-boxed-options");
    const boxedSettings = Settings.optionalSection("按潜影盒交付",
        "选择混杂盒交付或纯净盒交付", boxedDelivery, boxedOptions);
    byId("material-boxed-settings").replaceChildren(boxedSettings.root);
    const iceInsteadOfWater = Settings.switchControl(byId("material-ice-instead-of-water"));
    const skipWater = Settings.switchControl(byId("material-skip-water"));
    const skipLava = Settings.switchControl(byId("material-skip-lava"));
    const skipShulkerBoxes = Settings.switchControl(byId("material-skip-shulker-boxes"));
    const skipMinecarts = Settings.switchControl(byId("material-skip-minecarts"));
    const sourceZone = byId("material-source-zone");
    const Picker = window.StowlingResourcePicker;
    const facilities = window.StowlingTaskCleanupSettings.create(
        byId("material-storage-settings"),
        {facilities: true, fixedResumeMode: "CONTINUE", defaultLabel: "使用本任务交付位置"});
    const sourceSettings = Settings.bindDisclosure(byId("material-source-settings"),
        byId("material-source-summary"), byId("material-source-options"));
    const deliverySettings = Settings.bindDisclosure(byId("material-delivery-settings"),
        byId("material-delivery-summary"), byId("material-delivery-options"));
    const unstackableSettings = Settings.bindDisclosure(byId("material-unstackable-settings"),
        byId("material-unstackable-summary"), byId("material-unstackable-options"));
    const previewStatus = byId("material-preview-status");
    const saveStatus = byId("material-save-status");
    const preview = byId("material-preview");
    const items = byId("material-preview-items");
    const list = byId("material-task-list");
    const add = byId("new-material-task");
    const remove = byId("delete-material-task");
    const taskRows = new Map();
    let formHost = draftBody;
    let rows = [];
    let locations = new Map();
    let categoryZones = [];
    let revision = "";
    let current = null;
    let materials = {};
    let unsupported = {};
    let ready = false;
    let loading = false;
    let busy = false;
    let saving = false;
    let editVersion = 0;
    const autosave = Autosave.create(form, save, () => busy || loading || saving);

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

    const canView = () => (typeof S.canViewTask === "function"
        ? S.canViewTask("material_collection") : true);
    const canRun = () => (typeof S.canRunTask === "function"
        ? S.canRunTask("material_collection") : true);
    const canEdit = () => (typeof S.canEditTask === "function"
        ? S.canEditTask("material_collection") : true);
    const isAdmin = () => (typeof S.canManageRuntime === "function"
        ? S.canManageRuntime() : true);
    let activeRunIds = new Set();

    /** @returns {void} */
    function controls() {
        const disabled = busy || (loading && !ready) || !S.isConnected();
        const editAllowed = canEdit();
        const runAllowed = canRun();
        const admin = isAdmin();
        const editingRunning = !admin && Boolean(current?.id) && activeRunIds.has(current.id);
        add.hidden = !editAllowed;
        add.disabled = disabled || !revision || !editAllowed;
        form.querySelector("fieldset").disabled = disabled || !editAllowed || editingRunning;
        remove.hidden = !current?.id || !editAllowed;
        remove.disabled = disabled || !editAllowed || editingRunning;
        const isDraft = current?.id === null;
        draft.hidden = !isDraft;
        draftToggle.disabled = disabled;
        disclose(draftToggle, draftBody, isDraft && current.expanded);
        experiments.scope("MATERIAL");
        for (const [id, {button, body, state, run, badge, flags}] of taskRows) {
            StowlingStorageExperiments.setBadge(badge, "MATERIAL", current?.id === id ? experiments.read() : flags);
            const selected = current?.id === id;
            button.disabled = disabled;
            run.disabled = disabled || !runAllowed || (selected && current.dirty);
            run.title = !runAllowed ? "当前账号仅有查看权限" : "加入队列";
            state.textContent = selected && current.dirty ? "未保存修改" : "已保存";
            disclose(button, body, selected && current.expanded);
        }
    }

    /** @returns {void} */
    function notifyCount() {
        document.dispatchEvent(new CustomEvent("stowling:material-task-count", {
            detail: {count: rows.length, draftActive: current?.id === null}
        }));
    }

    /** @param {string} selected @returns {void} */
    function renderDestinations(selected) {
        destination.replaceChildren(new Option("选择交付位置", ""));
        for (const [value, label] of locations) {
            destination.add(new Option(label, value));
        }
        destination.value = selected;
        Picker.group(destination);
    }

    /** @param {string} selected @returns {void} */
    function renderSources(selected) {
        sourceZone.replaceChildren(new Option("全部可用库存", ""));
        for (const zone of categoryZones) {
            sourceZone.append(new Option("分类区 · " + zone.name, "category-zone:" + zone.id));
        }
        sourceZone.value = selected;
        Picker.group(sourceZone, undefined, "category-zones");
    }

    /** @returns {Record<string, number>} */
    function requestedMaterials() {
        const requested = {...materials};
        if (iceInsteadOfWater.checked || skipWater.checked) {
            const waterBuckets = requested["minecraft:water_bucket"];
            if (iceInsteadOfWater.checked && waterBuckets) {
                requested["minecraft:ice"] = (requested["minecraft:ice"] || 0) + waterBuckets;
            }
            delete requested["minecraft:water_bucket"];
        }
        if (skipLava.checked) {
            delete requested["minecraft:lava_bucket"];
        }
        for (const id of Object.keys(requested)) {
            const shulkerBox = id === "minecraft:shulker_box"
                || id.startsWith("minecraft:") && id.endsWith("_shulker_box");
            const minecart = id === "minecraft:minecart"
                || id.startsWith("minecraft:") && id.endsWith("_minecart");
            if ((skipShulkerBoxes.checked && shulkerBox) || (skipMinecarts.checked && minecart)) {
                delete requested[id];
            }
        }
        return requested;
    }

    /** @param {boolean} boxed @param {boolean} single @returns {string} */
    function deliveryMethod(boxed, single) {
        return boxed ? (single ? "纯净盒交付" : "混杂盒交付") : "散装交付";
    }

    /** @returns {void} */
    function renderSummaries() {
        const count = Object.keys(requestedMaterials()).length;
        const warnings = Object.keys(unsupported).length;
        byId("material-source-description").textContent = Object.keys(materials).length
            ? `${count} 种材料${warnings ? ` · ${warnings} 种需人工处理` : ""}`
            : warnings ? `${warnings} 种需人工处理` : "未选择投影";
        const target = locations.get(destination.value) || "选择交付位置";
        const method = deliveryMethod(boxedDelivery.checked, pureBoxes.checked);
        byId("material-delivery-description").textContent = `${target} · ${method}`;
        const rules = [];
        if (iceInsteadOfWater.checked) rules.push("普通冰替代水桶");
        if (skipWater.checked) rules.push("不收集水桶");
        if (skipLava.checked) rules.push("不收集岩浆桶");
        if (skipShulkerBoxes.checked) rules.push("不收集潜影盒");
        if (skipMinecarts.checked) rules.push("不收集矿车");
        byId("material-unstackable-description").textContent = rules.join(" · ") || "全部收集";
    }

    /** @returns {void} */
    function renderPreview() {
        const counts = Object.entries(requestedMaterials());
        const hasMaterials = Object.keys(materials).length > 0;
        preview.hidden = !hasMaterials && !Object.keys(unsupported).length;
        byId("material-preview-title").textContent = `材料清单 · ${counts.length} 种`;
        items.replaceChildren();
        if (hasMaterials && counts.length === 0) {
            items.append(S.element("li", "muted", "按当前设置无需收集材料"));
        }
        for (const [id, count] of counts) {
            items.append(S.element("li", "", `${id} × ${count}`));
        }
        for (const [id, count] of Object.entries(unsupported)) {
            items.append(S.element("li", "muted", `需人工处理 · ${id} × ${count}`));
        }
        renderSummaries();
        controls();
    }

    /** @param {boolean} pure @returns {void} */
    function selectBoxedMode(pure) {
        pureBoxes.checked = pure;
        mixedBoxes.checked = !pure;
        renderSummaries();
    }

    /** @param {object|null} task @returns {void} */
    function fillForm(task) {
        const params = task?.steps[0].parameters;
        materials = params ? JSON.parse(params.materials) : {};
        unsupported = {};
        file.value = "";
        renderDestinations(params?.targetRef || "");
        renderSources(params?.sourceZoneRef || "");
        const policy = task?.cleanupPolicy || {};
        experiments.set("MATERIAL", policy.storageExperiments);
        facilities.set({...policy, destinationRef: policy.destinationRef === params?.targetRef
            ? null : policy.destinationRef});
        boxedDelivery.checked = params?.boxedDelivery?.toLowerCase() === "true";
        pureBoxes.checked = params?.singleMaterialBoxes?.toLowerCase() === "true";
        mixedBoxes.checked = !pureBoxes.checked;
        iceInsteadOfWater.checked = params?.iceInsteadOfWater?.toLowerCase() === "true";
        skipWater.checked = params?.skipWaterBuckets?.toLowerCase() === "true";
        skipLava.checked = params?.skipLava === undefined
            ? iceInsteadOfWater.checked : params.skipLava.toLowerCase() === "true";
        skipShulkerBoxes.checked = params?.collectShulkerBoxes?.toLowerCase() === "false";
        skipMinecarts.checked = params?.collectMinecarts?.toLowerCase() === "false";
        boxedSettings.refresh();
        previewStatus.textContent = task ? "可上传新投影替换材料清单"
            : "选择投影文件后自动解析材料";
        showStatus(task ? "" : "选择投影和交付位置后自动保存");
        renderPreview();
    }

    /** @param {object|null} task @returns {void} */
    function selectTask(task) {
        const id = task?.id ?? null;
        const row = id ? taskRows.get(id) : {button: draftToggle, body: draftBody};
        if (busy || saving || !S.isConnected() || !row) return;
        if (current?.id === id) {
            current.expanded = !current.expanded;
        } else {
            if (current?.dirty && !window.confirm("当前修改尚未保存。仍要切换任务吗？")) return;
            autosave.cancel();
            current = {id, revision, task, expanded: true, dirty: false};
            row.body.append(form);
            formHost = row.body;
            sourceSettings.setExpanded(false);
            deliverySettings.setExpanded(false);
            unstackableSettings.setExpanded(false);
            fillForm(task);
        }
        controls();
        notifyCount();
        row.button.focus();
    }

    /** @returns {void} */
    function closeEditor() {
        autosave.cancel();
        current = null;
        controls();
        notifyCount();
    }

    /** @returns {SVGElement} */
    function materialTaskIcon() {
        const ns = "http://www.w3.org/2000/svg";
        const svg = document.createElementNS(ns, "svg");
        for (const [key, value] of Object.entries({width: "32", height: "32",
            viewBox: "0 0 32 32", fill: "none", stroke: "currentColor",
            "stroke-width": "1.65", "stroke-linecap": "round", "stroke-linejoin": "round",
            "aria-hidden": "true"})) {
            svg.setAttribute(key, value);
        }
        const sheet = document.createElementNS(ns, "rect");
        for (const [k, v] of Object.entries({x: "4", y: "5", width: "19", height: "22",
            rx: "2.5", fill: "var(--tile-left)"})) sheet.setAttribute(k, v);
        svg.append(sheet);
        for (const [fill, d] of [
            ["", "M8.5 11h10M8.5 15.5h8M8.5 20h5.5"],
            ["var(--tile-top)", "m17 17 6-3 6 3-6 3Z"],
            ["var(--tile-left)", "m17 17 6 3v7l-6-3Z"],
            ["var(--tile-right)", "m23 20 6-3v7l-6 3Z"]
        ]) {
            const path = document.createElementNS(ns, "path");
            if (fill) path.setAttribute("fill", fill);
            path.setAttribute("d", d);
            svg.append(path);
        }
        return svg;
    }

    /** @returns {void} */
    function renderRows() {
        const keep = new Set(rows.map((task) => task.id));
        for (const [id, row] of [...taskRows.entries()]) {
            if (keep.has(id)) continue;
            if (formHost === row.body) {
                draftBody.append(form);
                formHost = draftBody;
            }
            taskRows.delete(id);
        }
        const ordered = [];
        let targetHost = draftBody;
        for (const task of rows) {
            const parameters = task.steps[0].parameters;
            const target = locations.get(parameters.targetRef) || "交付位置";
            const method = deliveryMethod(parameters.boxedDelivery?.toLowerCase() === "true",
                parameters.singleMaterialBoxes?.toLowerCase() === "true");
            const desc = `${method} · ${target}`;
            let row = taskRows.get(task.id);
            if (!row) {
                const card = S.element("article", "move-saved-task");
                const head = S.element("div", "task-card-header");
                const summary = S.element("button", "move-task-summary");
                summary.type = "button";
                const body = S.element("div", "move-task-body");
                body.id = `material-task-body-${task.id}`;
                const expanded = current?.id === task.id && current.expanded;
                body.hidden = !expanded;
                void Settings.reveal(body, expanded);
                summary.setAttribute("aria-controls", body.id);
                const overview = S.element("span", "move-task-overview");
                const titleNode = S.element("strong", "", task.name);
                const descNode = S.element("span", "", desc);
                overview.append(titleNode, descNode);
                const kind = S.element("span", "move-task-kind");
                kind.append(materialTaskIcon());
                const state = S.element("span", "move-task-state", "已保存");
                const chevron = S.element("span", "move-task-chevron", "⌄");
                kind.setAttribute("aria-hidden", "true");
                chevron.setAttribute("aria-hidden", "true");
                summary.append(kind, overview, state, chevron);
                summary.addEventListener("click", () => {
                    selectTask(rows.find((item) => item.id === task.id));
                });
                const run = S.element("button", "secondary move-task-run material-task-run", "运行");
                run.type = "button";
                run.title = "加入队列";
                run.setAttribute("aria-label", `运行：${task.name}`);
                run.addEventListener("click", () => void runTask(task.id));
                head.append(summary, run);
                const badge = S.element("p", "task-experiment-active field-message");
                badge.setAttribute("role", "status");
                card.append(head, badge, body);
                row = {card, badge, titleNode, descNode, button: summary, body, state, run};
                taskRows.set(task.id, row);
            } else {
                row.titleNode.textContent = task.name;
                row.descNode.textContent = desc;
                row.run.setAttribute("aria-label", `运行：${task.name}`);
            }
            row.flags = task.cleanupPolicy?.storageExperiments;
            if (current?.id === task.id) {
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
        notifyCount();
    }

    /** @param {object} response @param {boolean} [refill] @returns {void} */
    function applyTasks(response, refill = true) {
        revision = response.revision;
        rows = response.tasks.filter((task) => task.steps.length === 1
            && task.steps[0].moduleId === moduleId);
        if (current?.id && !rows.some((task) => task.id === current.id)) {
            closeEditor();
        } else if (current && !current.dirty) {
            current.revision = revision;
            if (current.id) {
                current.task = rows.find((task) => task.id === current.id);
                if (refill) fillForm(current.task);
            }
        }
        renderRows();
    }

    /** @returns {Promise<void>} */
    async function load() {
        if (!canView()) {
            rows = [];
            ready = true;
            list.hidden = true;
            draft.hidden = true;
            add.hidden = true;
            renderRows();
            controls();
            return;
        }
        list.hidden = false;
        if (busy || loading || saving || !S.isConnected()) return;
        loading = true;
        if (!ready) controls();
        try {
            const [tasks, resources] = await Promise.all([S.request(endpoint), Picker.load()]);
            const {coordinates, regions} = resources;
            categoryZones = resources.categoryZones;
            locations = new Map();
            for (const point of coordinates) {
                locations.set(`coordinate:${point.id}`, `容器坐标 · ${point.name}`);
            }
            for (const region of regions) {
                locations.set(`region:${region.id}`, `区域 · ${region.name}`);
            }
            facilities.resources(coordinates, regions);
            renderDestinations(destination.value);
            renderSources(sourceZone.value);
            ready = true;
            applyTasks(tasks);
            renderSummaries();
        } catch (error) {
            S.handleError(error, "读取材料任务失败");
        } finally {
            loading = false;
            controls();
        }
    }

    /** @returns {Promise<void>} */
    async function parseFile() {
        const selected = file.files[0];
        if (!selected || busy || !current) return;
        const retained = Object.keys(materials).length ? "。已保留原材料清单" : "";
        if (!selected.name.toLowerCase().endsWith(".litematic")
                || selected.size > 8 * 1024 * 1024) {
            previewStatus.textContent = "请选择 8 MiB 以内的 .litematic 文件" + retained;
            file.value = "";
            return;
        }
        busy = true;
        renderPreview();
        previewStatus.textContent = "正在解析投影…";
        try {
            const result = await S.request("/v1/schematic-materials", {
                method: "POST",
                headers: {"Content-Type": "application/octet-stream"},
                body: selected
            });
            materials = result.items;
            unsupported = result.unsupported;
            markDirty();
            const warnings = Object.keys(unsupported).length;
            previewStatus.textContent = Object.keys(materials).length
                ? warnings ? `解析完成，${warnings} 种方块或实体需人工处理` : "解析完成"
                : "投影没有可收集的材料";
            sourceSettings.setExpanded(true);
        } catch (error) {
            previewStatus.textContent = error.message + retained;
            file.value = "";
        } finally {
            busy = false;
            renderPreview();
        }
    }

    /** @param {string} text @param {boolean} [error] @returns {void} */
    function showStatus(text, error = false) {
        saveStatus.textContent = text;
        saveStatus.classList.toggle("error", error);
    }

    /** @returns {void} */
    function markDirty() {
        editVersion += 1;
        current.dirty = true;
        showStatus("未保存修改");
        controls();
        autosave.schedule();
    }

    /** @returns {Promise<void>} */
    async function save() {
        if (busy || loading || saving || !current?.dirty || !S.isConnected()) return;
        if (!destination.value || !Object.keys(materials).length) {
            showStatus("请上传投影并选择交付位置", true);
            return;
        }
        const id = current.id;
        const previousRevision = revision;
        const version = editVersion;
        const targetRef = destination.value;
        const cleanup = facilities.read();
        const payload = {
            steps: [{
                ...(id ? {id: current.task.steps[0].id} : {}),
                moduleId: moduleId,
                parameters: {
                    targetRef,
                    ...(sourceZone.value ? {sourceZoneRef: sourceZone.value} : {}),
                    materials: JSON.stringify(materials),
                    boxedDelivery: String(boxedDelivery.checked),
                    singleMaterialBoxes: String(pureBoxes.checked),
                    iceInsteadOfWater: String(iceInsteadOfWater.checked),
                    skipWaterBuckets: String(skipWater.checked),
                    skipLava: String(skipLava.checked),
                    collectShulkerBoxes: String(!skipShulkerBoxes.checked),
                    collectMinecarts: String(!skipMinecarts.checked)
                }
            }],
            cleanupPolicy: {...cleanup, storageExperiments: experiments.read(), destinationRef: cleanup.destinationRef || targetRef}
        };
        saving = true;
        showStatus("正在自动保存…");
        try {
            const response = id
                ? await Autosave.write(`${endpoint}/${id}`, "PUT",
                    {...payload, revision: current.revision},
                    () => Autosave.latestRevision(endpoint, current.task,
                        (latest) => latest.tasks.find((task) => task.id === id)))
                : await Autosave.write(endpoint, "POST", payload);
            current.id = response.taskId || id;
            if (editVersion === version) {
                current.dirty = false;
            }
            applyTasks(response, false);
            changed(id ? {
                source: "material",
                action: "update",
                previousRevision,
                revision: response.revision
            } : null);
            showStatus(current.dirty ? "未保存修改" : "已自动保存");
        } catch (error) {
            showStatus(error.message, true);
        } finally {
            saving = false;
            controls();
            if (current?.dirty) autosave.schedule();
        }
    }

    /** @param {string} id @returns {Promise<void>} */
    async function runTask(id) {
        if (busy || taskRows.get(id)?.run.disabled) return;
        busy = true;
        controls();
        try {
            const run = await S.request(`/v1/tasks/${id}/runs`, {method: "POST"});
            S.showToast(run.state === "QUEUED" ? "材料任务已加入队列" : "材料任务已开始运行");
            document.dispatchEvent(new Event("stowling:monitor-refresh"));
        } catch (error) {
            S.handleError(error, "运行材料任务失败");
        } finally {
            busy = false;
            controls();
        }
    }

    /** @returns {Promise<void>} */
    async function deleteTask() {
        const task = rows.find((item) => item.id === current?.id);
        if (busy || !task || !window.confirm(`删除材料收集任务「${task.name}」？`)) return;
        busy = true;
        controls();
        try {
            const response = await S.request(`/v1/tasks/${task.id}`, {
                method: "DELETE",
                headers: {"Content-Type": "application/json"},
                body: JSON.stringify({revision})
            });
            applyTasks(response);
            changed();
            S.showToast("材料收集任务已删除");
        } catch (error) {
            S.handleError(error, "删除材料任务失败");
        } finally {
            busy = false;
            controls();
        }
    }

    /** @param {object|null} [detail] @returns {void} */
    function changed(detail = null) {
        document.dispatchEvent(detail
            ? new CustomEvent("stowling:material-tasks-changed", {detail})
            : new Event("stowling:material-tasks-changed"));
        document.dispatchEvent(detail
            ? new CustomEvent("stowling:tasks-changed", {detail})
            : new Event("stowling:tasks-changed"));
    }

    add.addEventListener("click", () => {
        if (current?.id === null && current.expanded) {
            draftToggle.focus();
        } else {
            selectTask(null);
        }
    });
    draftToggle.addEventListener("click", () => selectTask(null));
    remove.addEventListener("click", () => void deleteTask());
    byId("material-cancel").addEventListener("click", async () => {
        if (current?.dirty) await autosave.flush();
        if (current?.dirty && !window.confirm("关闭并放弃未保存的修改？")) return;
        const button = taskRows.get(current?.id)?.button || add;
        closeEditor();
        button.focus();
    });
    byId("refresh-move-tasks").addEventListener("click", () => void load());
    file.addEventListener("change", () => void parseFile());
    boxedDelivery.addEventListener("change", renderSummaries);
    mixedBoxes.addEventListener("change", () => selectBoxedMode(false));
    pureBoxes.addEventListener("change", () => selectBoxedMode(true));
    iceInsteadOfWater.addEventListener("change", () => {
        if (iceInsteadOfWater.checked) skipWater.checked = false;
        renderPreview();
    });
    skipWater.addEventListener("change", () => {
        if (skipWater.checked) iceInsteadOfWater.checked = false;
        renderPreview();
    });
    skipLava.addEventListener("change", renderPreview);
    skipShulkerBoxes.addEventListener("change", renderPreview);
    skipMinecarts.addEventListener("change", renderPreview);
    form.addEventListener("input", (event) => {
        renderSummaries();
        if (current && event.target !== file) markDirty();
    });
    form.addEventListener("submit", (event) => {
        event.preventDefault();
        void autosave.flush();
    });
    document.addEventListener("stowling:tasks-changed", (event) => {
        const detail = event?.detail;
        if (detail?.source === "material") return;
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
        const pending = Array.isArray(event.detail?.pending) ? event.detail.pending : [];
        activeRunIds = new Set(pending.map((run) => run.taskId).filter(Boolean));
        controls();
    });
    S.onConnected(load);
})();
