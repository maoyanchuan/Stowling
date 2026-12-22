(() => {
    "use strict";

    const moduleId = "ORGANIZE_CATEGORY_ZONES";
    const isTask = task => task.steps?.length === 1 && task.steps[0].moduleId === moduleId;
    // Existing tasks without the option must keep visiting every storage box.
    function modeFor(task) {
        return !task || task.steps[0].parameters?.cachedOnly?.toLowerCase() === "true" ? "cached" : "all";
    }
    function parameters(all, selection, overflow, empty, mode = "cached", allowBorrowEmptyBoxes = false) {
        if (!all && !selection.length) throw new Error("请选择分类区或文件夹");
        if (overflow && overflow === empty) throw new Error("空盒仓库与溢出区请分别选择");
        const result = all ? {allZones: "true"} : {targetRefs: JSON.stringify([...new Set(selection)])};
        result.cachedOnly = String(mode === "cached");
        if (overflow) result.overflowRef = overflow;
        if (empty) {
            result.emptyBoxRef = empty;
            if (allowBorrowEmptyBoxes) result.allowBorrowEmptyBoxes = "true";
        }
        return result;
    }
    globalThis.StowlingOrganizeZonesModel = Object.freeze({isTask, parameters, modeFor});
    if (typeof document === "undefined") return;

    const S = window.Stowling;
    const Picker = window.StowlingResourcePicker;
    const Autosave = window.StowlingTaskAutosave;
    const Drafts = window.StowlingTaskDrafts;
    const endpoint = "/v1/tasks";
    const source = "organize-zones";
    const id = name => document.getElementById(name);
    const add = id("new-organize-zones-task");
    const list = id("organize-zones-list");
    const draft = id("organize-zones-editor");
    const draftToggle = id("toggle-organize-zones-draft");
    const draftBody = id("organize-zones-draft-body");
    const form = id("organize-zones-form");
    const scope = id("organize-scope");
    const mode = id("organize-mode");
    const modeNote = id("organize-mode-note");
    const target = id("organize-targets");
    const overflow = id("organize-overflow");
    const empty = id("organize-empty");
    const borrowEmpty = id("organize-borrow-empty");
    const borrowEmptyRow = id("organize-borrow-empty-row");
    const remove = id("delete-organize-task");
    const selects = window.StowlingTaskSelect.create(form);
    const flow = window.StowlingTaskFlow?.create(id("organize-flow-section"), {
        initialStep: "scope",
        hasSkippable: true,
        onStepChange: () => selects?.refresh(true),
        onReset(key) {
            if (!current || busy || !canEdit() || states.has(current.task?.id)) return;
            if (key === "mode") {
                mode.value = "cached";
            } else if (key === "extra") {
                overflow.value = "";
                empty.value = "";
                if (borrowEmpty) borrowEmpty.checked = false;
            } else {
                return;
            }
            current.dirty = true;
            page.changed();
            controls();
        }
    });
    const rows = new Map();
    const zones = new Map();
    const receivers = new Map();
    const canEdit = () => S.canEditTask("organize_zones");
    let current = null;
    let selected = [];
    let revision;
    let busy = false;
    let states = new Map();
    let runs = new Map();
    const autosave = Autosave.create(form, save, () => busy);
    const page = window.StowlingTaskEditor.create({
        source, form, draftToggle, autosave, message: id("organize-message"),
        expanded: () => current?.expanded,
        collapse() { current.expanded = false; controls(); },
        problem(reason) {
            const located = page.locate(reason || error(), [
                [/空盒/, empty], [/溢出/, overflow], [/分类区|文件夹/, scope.value === "all" ? scope : target]
            ]);
            if (located?.[0]) {
                flow?.revealField(located[0]);
                controls();
            }
            return located;
        }
    });

    function error() {
        if (!zones.size) return "请先在坐标页添加分类区";
        if (scope.value !== "all" && selected.some(ref => !zones.has(ref))) return "请重新选择分类区或文件夹";
        if (empty.value && !receivers.has(empty.value)) return "请重新选择空盒仓库";
        if (overflow.value && !receivers.has(overflow.value)) return "请重新选择溢出区";
        try { read(); } catch (e) { return e.message; }
        return "";
    }

    function read() {
        return parameters(scope.value === "all", selected, overflow.value, empty.value, mode.value,
            Boolean(borrowEmpty?.checked));
    }

    function options(select, choices, values) {
        const entries = new Map(choices);
        for (const ref of values) if (!entries.has(ref)) entries.set(ref, "已失效，请重新选择");
        select.replaceChildren(...Array.from(entries, ([ref, label]) =>
            new Option(label, ref, false, values.includes(ref))));
        Picker.group(select, undefined, "regions", false);
    }

    function fill() {
        const params = current.task?.steps[0].parameters || {allZones: "true"};
        mode.value = modeFor(current.task);
        scope.value = params.allZones === "true" ? "all" : "selected";
        selected = JSON.parse(params.targetRefs || "[]");
        options(target, zones, selected);
        options(overflow, receivers, [params.overflowRef || ""]);
        options(empty, receivers, [params.emptyBoxRef || ""]);
        if (borrowEmpty) {
            borrowEmpty.checked = Boolean(params.emptyBoxRef)
                && String(params.allowBorrowEmptyBoxes).toLowerCase() === "true";
        }
        const scopeMissing = scope.value !== "all" && (!selected.length || selected.some(ref => !zones.has(ref)));
        flow?.resetView(scopeMissing ? "scope" : "scope");
        page.showMessage(current.task ? "" : "等待自动保存…");
    }

    function controls() {
        const locked = busy || !revision || !S.isConnected();
        const admin = S.canManageRuntime();
        add.hidden = !canEdit();
        add.disabled = locked || !canEdit();
        const creating = current?.task === null;
        draft.hidden = !creating;
        draftToggle.disabled = locked;
        page.disclose(draftToggle, draftBody, creating && current.expanded, "整理分类区",
            creating ? (current?.localDraftId || "") : "");
        const running = states.has(current?.task?.id);
        form.querySelector("fieldset").disabled = locked || !canEdit();
        remove.hidden = !current?.task || !canEdit();
        remove.disabled = locked || !canEdit() || (!admin && running);
        id("organize-selection").hidden = scope.value === "all";
        const hasEmptyWarehouse = Boolean(empty.value);
        if (borrowEmptyRow) borrowEmptyRow.hidden = !hasEmptyWarehouse;
        if (borrowEmpty) {
            if (!hasEmptyWarehouse) borrowEmpty.checked = false;
            borrowEmpty.disabled = locked || !canEdit() || !hasEmptyWarehouse;
        }
        const note = mode.value === "cached"
            ? "只开缓存里有异常的箱子，不检查纯位置错乱。"
            : "逐箱开箱核对，连摆放错位也会一并排好。";
        if (modeNote.textContent !== note) modeNote.textContent = note;
        if (flow) {
            const cleanName = text => String(text || "")
                .replace(/^(?:仓库|区域|坐标|点位|分类区|文件夹)\s*·\s*/, "")
                .replace(/（\d+\s*个[^）]+）\s*$/, "").trim();
            const isAll = scope.value === "all";
            const validSelected = selected.filter(ref => zones.has(ref));
            const scopeInvalid = !isAll && (!selected.length || validSelected.length !== selected.length);
            const scopeVal = isAll ? "全部分类区"
                : scopeInvalid ? (selected.length ? "含已失效选区" : "请选择分类区")
                : validSelected.length === 1 ? cleanName(zones.get(validSelected[0]))
                : `${cleanName(zones.get(validSelected[0]))} 等 ${validSelected.length} 项`;
            const modeAll = mode.value === "all";
            const extraConflict = Boolean(overflow.value && overflow.value === empty.value)
                || Boolean(overflow.value && !receivers.has(overflow.value))
                || Boolean(empty.value && !receivers.has(empty.value));
            const extraParts = [];
            if (overflow.value) extraParts.push("溢出：" + (cleanName(receivers.get(overflow.value)) || "已选位置"));
            if (empty.value) {
                const emptyLabel = cleanName(receivers.get(empty.value)) || "已选仓库";
                extraParts.push("空盒：" + emptyLabel + (borrowEmpty?.checked ? "（可借用）" : ""));
            }
            const hasExtra = extraParts.length > 0;
            flow.render([
                {
                    key: "scope", idx: "01", name: "整理范围",
                    state: scopeInvalid ? "missing" : "active",
                    tag: scopeInvalid ? "待填" : "必选",
                    tagClass: scopeInvalid ? "is-miss" : "is-req",
                    val: scopeVal
                },
                {
                    key: "mode", idx: "02", name: "整理方式",
                    state: modeAll ? "active" : "default",
                    tag: modeAll ? "生效" : "默认",
                    tagClass: modeAll ? "is-req" : "is-skip",
                    val: modeAll ? "全部整理" : "仅整理异常箱子",
                    canReset: modeAll,
                    resetLabel: "恢复默认"
                },
                {
                    key: "extra", idx: "03", name: "溢出与空盒", optional: true,
                    state: extraConflict ? "missing" : hasExtra ? "active" : "skip",
                    tag: extraConflict ? "待填" : hasExtra ? "生效" : "跳过",
                    tagClass: extraConflict ? "is-miss" : hasExtra ? "is-req" : "is-skip",
                    val: extraConflict ? "位置冲突或失效" : hasExtra ? extraParts.join(" · ") : "默认跳过 · 留在原箱",
                    canReset: hasExtra,
                    resetLabel: "恢复跳过"
                }
            ]);
        }
        for (const option of target.options) option.dataset.selectionOrder = String(selected.indexOf(option.value));
        selects.refresh(true);
        for (const [key, row] of rows) {
            const editing = current?.task?.id === key;
            const state = states.get(key)?.state;
            const stopping = state === "INTERRUPTING" || state === "INTERRUPTION_FAILED";
            const dirty = editing && current.dirty;
            row.button.disabled = locked;
            page.disclose(row.button, row.body, editing && current.expanded, "整理分类区");
            row.toggle.checked = Boolean(state) && !stopping;
            row.toggle.title = state && !admin ? "仅管理员可停止正在运行的任务"
                : !state && !S.canRunTask("organize_zones") ? "当前账号仅有查看权限"
                : dirty ? "请先保存修改" : state ? "停止整理" : "开始整理";
            row.toggle.disabled = locked || stopping || dirty || (state ? !admin : !S.canRunTask("organize_zones"));
            const message = runs.get(key)?.message;
            row.result.textContent = state === "QUEUED" ? "排队中" : state === "INTERRUPTING" ? "正在停止"
                : state === "INTERRUPTION_FAILED" ? message || "收尾失败，请核对物品" : message || "";
            row.result.hidden = !row.result.textContent;
        }
    }

    function count() {
        document.dispatchEvent(new CustomEvent("stowling:organize-task-count", {
            detail: {count: rows.size, draftActive: current?.task === null}
        }));
    }

    function open(task = null) {
        if (busy || !revision) return;
        if (current && current.task?.id === task?.id) {
            current.expanded = !current.expanded;
        } else {
            if (!page.switchDraft(current?.dirty, Boolean(current?.localDraftId && Drafts?.get(current.localDraftId)))) return;
            current = {task, expanded: true, dirty: !task, revision,
                localDraftId: task ? "" : (Drafts?.newId("organize-zones") || "")};
            (task ? rows.get(task.id).body : draftBody).append(form);
            fill();
            if (!task) autosave.schedule();
        }
        if (current.expanded) page.claim();
        controls();
        count();
    }

    function makeRow(task) {
        const card = S.element("article", "pickup-task-module refresh-cache-task-module");
        card.dataset.taskId = task.id;
        const header = draft.querySelector(".pickup-task-header").cloneNode(true);
        const title = header.querySelector("h3");
        const name = S.element("span");
        title.replaceChildren(title.querySelector("svg"), name);
        const button = header.querySelector("button");
        button.removeAttribute("id");
        const body = S.element("div", "pickup-task-body");
        body.id = "organize-body-" + task.id;
        body.hidden = true;
        button.setAttribute("aria-controls", body.id);
        const toggle = header.querySelector("input");
        const result = S.element("p", "move-task-result");
        result.setAttribute("role", "status");
        card.append(header, result, body);
        const row = {card, name, button, toggle, result, body, task};
        button.addEventListener("click", () => open(row.task));
        toggle.addEventListener("change", () => void switchTask(task.id, toggle.checked));
        return row;
    }

    function apply(response, savedId) {
        revision = response.revision;
        const tasks = response.tasks.filter(isTask);
        const keep = new Set(tasks.map(task => task.id));
        for (const [key, row] of rows) {
            if (keep.has(key)) continue;
            row.card.remove();
            rows.delete(key);
        }
        for (const task of tasks) {
            const row = rows.get(task.id) || makeRow(task);
            rows.set(task.id, row);
            row.task = task;
            row.name.textContent = task.name;
            row.toggle.setAttribute("aria-label", "运行任务 " + task.name);
            if (!row.card.isConnected) list.append(row.card);
        }
        const key = savedId || current?.task?.id;
        if (key && !rows.has(key)) {
            current = null;
            autosave.cancel();
            draftBody.append(form);
        } else if (current && (savedId || !current.dirty)) {
            current.revision = revision;
            if (key) {
                current.task = rows.get(key).task;
                rows.get(key).body.append(form);
            }
            if (!savedId) fill();
        }
        count();
    }

    async function load() {
        if (!S.canViewTask("organize_zones")) {
            add.hidden = list.hidden = draft.hidden = true;
            count();
            return;
        }
        if (busy || !S.isConnected()) return;
        busy = true;
        try {
            const [data, resources] = await Promise.all([S.request(endpoint), Picker.load()]);
            zones.clear();
            receivers.clear();
            receivers.set("", "不指定 · 留在原箱");
            for (const item of Picker.folderOptions(resources, ["category-zone"])) zones.set(item.value, item.label);
            for (const item of resources.categoryZones || []) zones.set("category-zone:" + item.id, "分类区 · " + item.name);
            for (const [type, label, items] of [["warehouse", "仓库", resources.catalog?.warehouses],
                    ["region", "区域", resources.regions], ["coordinate", "坐标", resources.coordinates]]) {
                for (const item of items || []) receivers.set(type + ":" + item.id, label + " · " + item.name);
            }
            list.hidden = false;
            apply(data);
        } catch (e) {
            S.handleError(e, "读取整理任务失败");
        } finally {
            busy = false;
            controls();
        }
    }

    function changed() {
        for (const event of ["stowling:organize-tasks-changed", "stowling:tasks-changed"]) {
            document.dispatchEvent(new CustomEvent(event, {detail: {source}}));
        }
    }

    async function save() {
        if (!current || !canEdit() || !S.isConnected()) return;
        const issue = error();
        if (issue) return page.showMessage(issue, true);
        const task = current.task;
        if (task && !current.dirty) return;
        busy = true;
        controls();
        try {
            const payload = {
                steps: [{...(task ? {id: task.steps[0].id} : {}), moduleId, parameters: read()}],
                cleanupPolicy: {...task?.cleanupPolicy, yieldMode: "NEVER"}
            };
            if (task) {
                payload.revision = current.revision;
                for (const key of ["priority", "repeatWhenIdle", "interruptionMode", "interruptionTaskRef",
                        "defaultInterruptionFlow", "requeueAfterInterruption", "folderId"]) payload[key] = task[key];
            }
            const data = task ? await Autosave.write(endpoint + "/" + task.id, "PUT", payload,
                () => Autosave.latestRevision(endpoint, task, latest => latest.tasks.find(t => t.id === task.id)))
                : await Autosave.write(endpoint, "POST", payload);
            if (current.localDraftId) {
                Drafts?.remove(current.localDraftId);
                current.localDraftId = "";
            }
            current.dirty = false;
            apply(data, data.taskId || task?.id);
            page.showMessage("已保存，可用右侧开关启动整理");
            changed();
        } catch (e) {
            page.showMessage(e.message, true);
        } finally {
            busy = false;
            controls();
        }
    }

    async function switchTask(key, start) {
        busy = true;
        controls();
        try {
            if (start) {
                const run = await Autosave.write(endpoint + "/" + key + "/runs", "POST", {});
                states.set(key, run);
                runs.set(key, run);
                S.showToast(run.state === "QUEUED" ? "整理任务已加入队列" : "已开始整理分类区");
            } else {
                const run = states.get(key);
                await S.request("/v1/task-runs/" + encodeURIComponent(run.runId) + "/cancel", {method: "POST"});
                states.set(key, {...run, state: "INTERRUPTING"});
                S.showToast("正在停止整理");
            }
        } catch (e) {
            if (start) page.startFailed(rows.get(key).toggle, e);
            S.handleError(e, "切换整理任务失败");
        } finally {
            document.dispatchEvent(new Event("stowling:monitor-refresh"));
            busy = false;
            controls();
        }
    }

    remove.addEventListener("click", async () => {
        const task = current?.task;
        if (!task || busy || !window.confirm("删除整理任务「" + task.name + "」？")) return;
        busy = true;
        autosave.cancel();
        controls();
        try {
            const data = await Autosave.write(endpoint + "/" + task.id, "DELETE", {revision: current.revision});
            apply(data);
            changed();
        } catch (e) {
            S.handleError(e, "删除整理任务失败");
        } finally {
            busy = false;
            controls();
        }
    });
    page.bindEntry(add, () => current?.task === null, () => open());
    draftToggle.addEventListener("click", () => open());
    form.addEventListener("input", () => {
        if (!current) return;
        const chosen = Array.from(target.selectedOptions, option => option.value);
        selected = selected.filter(ref => chosen.includes(ref)).concat(chosen.filter(ref => !selected.includes(ref)));
        current.dirty = true;
        if (!current.task && current.localDraftId) {
            const issue = error();
            if (issue) {
                Drafts?.save({
                    id: current.localDraftId,
                    type: "organize-zones",
                    name: "草稿 · 新建整理分类区",
                    kindLabel: "整理分类区",
                    missingText: issue,
                    data: {scope: scope.value, selected: [...selected], mode: mode.value,
                        overflow: overflow.value, empty: empty.value,
                        allowBorrowEmptyBoxes: Boolean(borrowEmpty?.checked)}
                });
            }
        }
        page.changed();
        controls();
    });
    Drafts?.register("organize-zones", {
        open(saved, options = {}) {
            if (busy || !revision) return;
            if (!page.switchDraft(current?.dirty, Boolean(current?.localDraftId && Drafts?.get(current.localDraftId)))) return;
            current = {task: null, expanded: true, dirty: true, revision, localDraftId: saved.id};
            draftBody.append(form);
            fill();
            const d = saved.data || {};
            if (d.scope) scope.value = d.scope;
            if (d.mode) mode.value = d.mode;
            selected = Array.isArray(d.selected) ? [...d.selected] : [];
            options(target, zones, selected);
            options(overflow, receivers, [d.overflow || ""]);
            options(empty, receivers, [d.empty || ""]);
            if (borrowEmpty) borrowEmpty.checked = Boolean(d.empty) && Boolean(d.allowBorrowEmptyBoxes);
            page.claim();
            controls();
            count();
            const issue = error();
            if (issue) {
                page.showMessage(issue, Boolean(options.locateMissing));
            } else {
                page.changed();
            }
        },
        discard(draftId) {
            if (current?.localDraftId === draftId) {
                current = null;
                autosave.cancel();
                draftBody.append(form);
                controls();
                count();
            }
        }
    });
    id("refresh-move-tasks").addEventListener("click", () => void load());
    document.addEventListener("stowling:tasks-changed", ({detail}) => {
        if (detail?.source !== source) void load();
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:task-switch-changed", ({detail}) => {
        if (revision === detail.previousRevision) revision = detail.revision;
        if (current?.revision === detail.previousRevision) current.revision = detail.revision;
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:refresh-task-status", ({detail}) => {
        states = new Map(detail.pending.map(run => [run.taskId, run]));
        controls();
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:task-runs-updated", ({detail}) => {
        runs = new Map();
        for (const run of detail.runs || []) {
            if (!runs.has(run.taskId) || Date.parse(run.updatedAt) >= Date.parse(runs.get(run.taskId).updatedAt)) {
                runs.set(run.taskId, run);
            }
        }
        controls();
    }, window.Stowling?.pageEvents);
    S.onConnected(load);
})();
