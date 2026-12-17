(() => {
    "use strict";

    let writing = false;
    const pending = new Set();

    window.Stowling?.guard?.(() => !writing && pending.size === 0);
    window.addEventListener("beforeunload", (event) => {
        if (!writing && pending.size === 0) return;
        event.preventDefault();
        event.returnValue = true;
    }, window.Stowling?.pageEvents);

    /**
     * @param {HTMLFormElement} form
     * @param {() => Promise<void>} save
     * @param {() => boolean} blocked
     * @returns {{schedule: () => void, flush: () => Promise<void>, cancel: () => void}}
     */
    function create(form, save, blocked) {
        let timer;

        /** @returns {void} */
        function cancel() {
            window.clearTimeout(timer);
            pending.delete(form);
        }

        /** @returns {void} */
        function schedule() {
            cancel();
            pending.add(form);
            timer = window.setTimeout(() => void flush(), 450);
        }

        /** @returns {Promise<void>} */
        async function flush() {
            cancel();
            if (writing || blocked()) {
                schedule();
                return;
            }
            const input = document.activeElement;
            const retainFocus = input && form.contains(input);
            const start = input?.selectionStart;
            const end = input?.selectionEnd;
            writing = true;
            try {
                await save();
            } finally {
                writing = false;
                if (retainFocus && input.isConnected && document.activeElement === document.body) {
                    input.focus({preventScroll: true});
                    if (typeof start === "number") input.setSelectionRange(start, end);
                }
            }
        }

        return {schedule, flush, cancel};
    }

    /**
     * @param {string} path
     * @param {string} method
     * @param {object} payload
     * @param {() => Promise<string>} [rebase]
     * @returns {Promise<object>}
     */
    async function write(path, method, payload, rebase) {
        /** @param {object} body @returns {Promise<object>} */
        const send = (body) => window.Stowling.request(path, {
            method,
            headers: {"Content-Type": "application/json"},
            body: JSON.stringify(body)
        });
        try {
            const result = await send(payload);
            if (method === "PUT" && typeof document !== "undefined"
                    && typeof document.dispatchEvent === "function"
                    && typeof CustomEvent === "function") {
                document.dispatchEvent(new CustomEvent("stowling:task-saved", {
                    detail: {path, method}
                }));
            }
            return result;
        } catch (error) {
            if (!rebase || error.status !== 409 || error.code !== "revision_conflict") throw error;
            const result = await send({...payload, revision: await rebase()});
            if (method === "PUT" && typeof document !== "undefined"
                    && typeof document.dispatchEvent === "function"
                    && typeof CustomEvent === "function") {
                document.dispatchEvent(new CustomEvent("stowling:task-saved", {
                    detail: {path, method}
                }));
            }
            return result;
        }
    }

    /**
     * @param {string} endpoint
     * @param {object|null} original
     * @param {(response: object) => object} [find]
     * @returns {Promise<string>}
     */
    async function latestRevision(endpoint, original, find) {
        const latest = await window.Stowling.request(endpoint);
        if (find && JSON.stringify(find(latest)) !== JSON.stringify(original)) {
            throw new Error("此任务已在其他位置修改，请刷新后重新打开任务。");
        }
        return latest.revision;
    }

    window.StowlingTaskAutosave = Object.freeze({create, write, latestRevision});
})();

// All task editors share the same draft, disclosure and validation interactions.
(() => {
    "use strict";

    let nextIssue = 0;
    const helpers = new WeakMap();

    function expandParents(form, field) {
        const flowPanel = field.closest?.("[data-flow-panel]");
        if (flowPanel?.hidden) {
            const stepKey = flowPanel.dataset?.flowPanel;
            const flowSection = flowPanel.closest?.(".classify-flow-section");
            const hideBtn = flowSection?.querySelector?.('[data-flow-hide-skipped][aria-pressed="true"]');
            if (hideBtn && typeof hideBtn.click === "function") hideBtn.click();
            const tab = stepKey && flowSection?.querySelector?.(`[data-flow-step="${CSS.escape(stepKey)}"]`);
            if (tab && !tab.disabled && typeof tab.click === "function") tab.click();
        }
        const parents = [];
        for (let node = field.parentElement; node && node !== form; node = node.parentElement) {
            parents.unshift(node);
        }
        for (const node of parents) {
            const toggle = node.matches("details")
                ? node.querySelector(":scope > summary")
                : node.id && form.querySelector(`[aria-controls="${CSS.escape(node.id)}"]`);
            if (toggle && !toggle.disabled && toggle.getAttribute("aria-expanded") === "false") {
                toggle.click();
            }
        }
    }

    // Preserve the native disabled switch. Its wrapper only explains the blocked action.
    function bindHelp(control, explain) {
        let wrapper = helpers.get(control);
        if (!control.disabled || control.hidden || control.getAttribute("aria-busy") === "true") {
            if (wrapper?.parentNode) wrapper.replaceWith(control);
            return;
        }
        if (!wrapper) {
            wrapper = document.createElement("span");
            wrapper.className = "task-switch-help";
            helpers.set(control, wrapper);
            wrapper.addEventListener("click", () => {
                if (control.disabled) explain(control);
            });
            wrapper.addEventListener("keydown", event => {
                if (!control.disabled || !["Enter", " "].includes(event.key)) return;
                event.preventDefault();
                explain(control);
            });
        }
        if (control.parentElement !== wrapper) {
            control.before(wrapper);
            wrapper.append(control);
        }
        wrapper.tabIndex = 0;
        wrapper.setAttribute("role", "button");
        wrapper.setAttribute("aria-label", (control.getAttribute("aria-label") || "任务开关") + "，查看原因");
        wrapper.title = control.title || "查看无法启动的原因";
    }

    function enhanceOptionChevrons(form) {
        if (!form?.querySelectorAll || typeof document.createElementNS !== "function") return;
        const selector = ".settings-option-toggle > .settings-chevron, "
            + "#robot-warehouse-toggle > .move-task-chevron, #auto-follow-up-toggle > .move-task-chevron";
        for (const arrow of form.querySelectorAll(selector)) {
            if (typeof arrow?.classList?.add !== "function") continue;
            arrow.classList.add("task-option-chevron");
            if (arrow.querySelector?.("svg")) continue;
            const icon = document.createElementNS("http://www.w3.org/2000/svg", "svg");
            for (const [name, value] of Object.entries({width: "18", height: "18",
                viewBox: "0 0 24 24", fill: "none", stroke: "currentColor",
                "stroke-width": "1.8", "stroke-linecap": "round", "stroke-linejoin": "round"})) {
                icon.setAttribute(name, value);
            }
            const path = document.createElementNS("http://www.w3.org/2000/svg", "path");
            path.setAttribute("d", "m6 9 6 6 6-6");
            icon.append(path);
            arrow.replaceChildren(icon);
        }
    }

    function create({source, form, message, draftToggle, expanded, collapse, autosave, problem}) {
        enhanceOptionChevrons(form);
        let clearIssue = () => {};
        let lastError = "";
        function showMessage(text, error = false) {
            if (!error) clearIssue();
            lastError = error ? text || "保存失败，请重试" : "";
            message.hidden = !text && !error;
            message.textContent = lastError || text;
            message.classList.toggle("error", error);
        }

        function mark(anchor, text, field) {
            clearIssue();
            const note = document.createElement("p");
            note.className = "task-issue";
            note.id = "task-issue-" + ++nextIssue;
            note.setAttribute("role", "alert");
            note.textContent = text;
            anchor.after(note);
            const focus = field || anchor;
            const oldDescription = focus.getAttribute("aria-describedby");
            focus.setAttribute("aria-describedby", [oldDescription, note.id].filter(Boolean).join(" "));
            if (field) field.setAttribute("aria-invalid", "true");
            clearIssue = () => {
                note.remove();
                if (field) field.removeAttribute("aria-invalid");
                if (oldDescription) focus.setAttribute("aria-describedby", oldDescription);
                else focus.removeAttribute("aria-describedby");
                clearIssue = () => {};
            };
            if (field) field.focus({preventScroll: true});
            const scroll = () => {
                if (note.isConnected) anchor.scrollIntoView({block: "center", inline: "nearest"});
            };
            scroll();
            // The outer card and nested settings can expand at the same time.
            const card = anchor.closest("article");
            const reveals = card?.getAnimations({subtree: true}).filter(item =>
                item.effect?.getKeyframes().some(frame => "height" in frame)) || [];
            if (reveals.length) Promise.allSettled(reveals.map(item => item.finished)).then(scroll);
        }

        function explain(control, reason = "") {
            const header = control.closest(".pickup-task-header");
            if (!header) return;
            const toggle = header.querySelector(".pickup-task-expand");
            const blocked = control.title || "";
            if (!window.Stowling.isConnected()) return mark(header, "连接已断开，请重新连接后再试。");
            if (!reason && /权限|管理员/.test(blocked)) return mark(header, blocked);
            if (reason && (/权限|连接|登录|管理员/.test(reason) || !problem(reason))) return mark(header, reason);
            const body = document.getElementById(toggle.getAttribute("aria-controls"));
            if (toggle.getAttribute("aria-expanded") !== "true") toggle.click();
            if (!body?.contains(form) || !expanded()) {
                return mark(header, reason || "请先完成当前任务的编辑，再查看此任务。");
            }
            const issue = problem(reason || lastError);
            if (!issue) return mark(header, reason || lastError || "设置正在保存，请稍后再试。");
            const [field, text] = issue;
            if (!field) return mark(header, text);
            expandParents(form, field);
            const focus = field.closest(".task-select-wrap")?.querySelector(".task-select-trigger") || field;
            const row = focus.closest(".move-field, .settings-row, .craft-restock-source-row") || focus;
            if (!focus.getClientRects().length || focus.closest("[inert]")) return mark(header, text);
            mark(row, text, focus);
        }

        function startFailed(control, error) {
            // Let the switch finish rolling back before opening its card.
            queueMicrotask(() => {
                if (control?.isConnected) explain(control, error.message || "任务启动失败，请重试。");
            });
        }

        function disclose(button, body, open, name, draftId = "") {
            button.setAttribute("aria-expanded", String(open));
            if (name) button.setAttribute("aria-label", (open ? "收起" : "展开") + name + "设置");
            body.inert = !open;
            const staged = Boolean(document.getElementById?.("hero-editor-host") || document.querySelector?.("#hero-editor-host"));
            void window.StowlingSettings.reveal(body, open, staged ? {instant: true} : undefined);
            const header = button.parentElement;
            if (header?.matches?.(".pickup-task-header")) {
                const control = header.querySelector("input.settings-switch");
                if (control) bindHelp(control, explain);
            }
            if (typeof document.dispatchEvent === "function" && typeof CustomEvent === "function") {
                document.dispatchEvent(new CustomEvent("stowling:task-disclose", {
                    detail: {source, button, body, open: Boolean(open), name: name || "", draftId: draftId || ""}
                }));
            }
        }

        function bindEntry(button, isDraft, start) {
            button.addEventListener("click", () => {
                if (!isDraft()) return start();
                if (!expanded()) draftToggle.click();
                draftToggle.focus();
            });
        }

        function claim() {
            document.dispatchEvent(new CustomEvent("stowling:task-card-open", {detail: {source}}));
        }
        document.addEventListener("stowling:task-card-open", event => {
            clearIssue();
            if (event.detail?.source !== source && expanded()) collapse();
        }, window.Stowling?.pageEvents);
        form.addEventListener("input", () => clearIssue());
        form.addEventListener("submit", event => {
            event.preventDefault();
            void autosave.flush();
        });

        function switchDraft(dirty, stashed = false) {
            if (dirty && !stashed && !window.confirm("当前修改尚未保存，切换任务会丢弃修改。继续？")) return false;
            autosave.cancel();
            clearIssue();
            lastError = "";
            return true;
        }
        function locate(text, fields) {
            if (!text) return null;
            const match = fields.find(([pattern]) => pattern.test(text));
            if (!match) return null;
            const target = match[1];
            return [typeof target === "string" ? form.querySelector("#" + target) : target, text];
        }
        function changed() {
            showMessage("未保存修改");
            autosave.schedule();
        }
        return {bindEntry, claim, disclose, showMessage, switchDraft, changed, startFailed, locate};
    }

    window.StowlingTaskEditor = Object.freeze({create});
})();

// Shared step-flow controller for visual task configuration editors.
(() => {
    "use strict";

    /**
     * @param {boolean} [dashed]
     * @returns {HTMLElement}
     */
    function buildArrowH(dashed = false) {
        const wrap = document.createElement("span");
        wrap.className = "classify-flow-arrow-h" + (dashed ? " is-dashed" : "");
        wrap.setAttribute("aria-hidden", "true");
        if (typeof document.createElementNS !== "function") return wrap;
        const ns = "http://www.w3.org/2000/svg";
        const svg = document.createElementNS(ns, "svg");
        for (const [k, v] of Object.entries({width: "24", height: "14", viewBox: "0 0 24 14", fill: "none"})) {
            svg.setAttribute(k, v);
        }
        const line = document.createElementNS(ns, "path");
        line.setAttribute("d", "M2 7H19");
        line.setAttribute("stroke", "currentColor");
        line.setAttribute("stroke-width", "1.5");
        line.setAttribute("stroke-linecap", "round");
        if (dashed) line.setAttribute("stroke-dasharray", "3 3");
        const head = document.createElementNS(ns, "path");
        head.setAttribute("d", "M15.5 3.5L20 7L15.5 10.5");
        head.setAttribute("stroke", "currentColor");
        head.setAttribute("stroke-width", "1.5");
        head.setAttribute("stroke-linecap", "round");
        head.setAttribute("stroke-linejoin", "round");
        svg.append(line, head);
        wrap.append(svg);
        return wrap;
    }

    /** @returns {HTMLElement} */
    function buildTurn() {
        const turn = document.createElement("div");
        turn.className = "classify-flow-turn";
        turn.setAttribute("aria-hidden", "true");
        const upper = document.createElement("div");
        upper.className = "classify-turn-upper";
        const lower = document.createElement("div");
        lower.className = "classify-turn-lower";
        if (typeof document.createElementNS === "function") {
            const ns = "http://www.w3.org/2000/svg";
            const svg = document.createElementNS(ns, "svg");
            svg.setAttribute("class", "classify-turn-arrow-down");
            svg.setAttribute("viewBox", "0 0 12 8");
            svg.setAttribute("fill", "none");
            const path = document.createElementNS(ns, "path");
            path.setAttribute("d", "M2 2L6 6.5L10 2");
            path.setAttribute("stroke", "currentColor");
            path.setAttribute("stroke-width", "1.5");
            path.setAttribute("stroke-linecap", "round");
            path.setAttribute("stroke-linejoin", "round");
            svg.append(path);
            lower.append(svg);
        }
        turn.append(upper, lower);
        return turn;
    }

    /**
     * @param {HTMLElement | null} section
     * @param {{
     *   initialStep?: string,
     *   hasSkippable?: boolean,
     *   onStepChange?: (key: string) => void,
     *   onReset?: (key: string) => void
     * }} [options]
     * @returns {object | null}
     */
    function create(section, options = {}) {
        if (!section || typeof section.querySelector !== "function"
                || typeof section.querySelectorAll !== "function") {
            return null;
        }
        const canvas = section.querySelector("[data-flow-canvas]");
        const hideBtn = section.querySelector("[data-flow-hide-skipped]");
        const skipLegend = section.querySelector("[data-flow-skip-legend]");
        const stage = section.querySelector("[data-flow-stage]");
        const pill = section.querySelector("[data-flow-step-pill]");
        const title = section.querySelector("[data-flow-step-title]");
        const resetBtn = section.querySelector("[data-flow-reset]");
        const prevBtn = section.querySelector("[data-flow-prev]");
        const nextBtn = section.querySelector("[data-flow-next]");
        if (!canvas || !stage) return null;

        let activeStep = options.initialStep || "";
        let hideSkipped = false;
        let layoutKey = "";
        let lastSteps = [];
        const nodeRefs = new Map();

        function closeDrawers() {
            const openTrigger = stage.querySelector?.('.task-select-trigger[aria-expanded="true"]');
            if (openTrigger && typeof openTrigger.click === "function") {
                openTrigger.click();
            }
        }

        function visibleList(steps) {
            return hideSkipped ? steps.filter(step => step.state !== "skip") : steps;
        }

        function buildCell(step, showArrow, dashedArrow) {
            const cell = document.createElement("div");
            cell.className = "classify-flow-cell";
            const button = document.createElement("button");
            button.className = "classify-flow-node";
            button.type = "button";
            button.setAttribute("role", "tab");
            button.dataset.flowStep = step.key;
            const top = document.createElement("span");
            top.className = "classify-node-top";
            const idxWrap = document.createElement("span");
            idxWrap.className = "classify-node-idx";
            const dot = document.createElement("span");
            dot.className = "classify-node-dot";
            dot.setAttribute("aria-hidden", "true");
            const idxText = document.createElement("span");
            idxText.textContent = step.idx;
            idxWrap.append(dot, idxText);
            const tag = document.createElement("span");
            tag.className = "classify-node-tag";
            top.append(idxWrap, tag);
            const name = document.createElement("span");
            name.className = "classify-node-name";
            name.textContent = step.name;
            const val = document.createElement("span");
            val.className = "classify-node-val";
            val.textContent = step.val;
            button.append(top, name, val);
            button.addEventListener("click", () => {
                if (activeStep === step.key) return;
                closeDrawers();
                activeStep = step.key;
                render(lastSteps);
                options.onStepChange?.(activeStep);
            });
            cell.append(button);
            if (showArrow) cell.append(buildArrowH(dashedArrow));
            nodeRefs.set(step.key, {button, tag, val});
            return cell;
        }

        /** @param {Array<object>} steps @returns {void} */
        function render(steps) {
            if (!Array.isArray(steps) || !steps.length) return;
            lastSteps = steps;
            const hasOptional = options.hasSkippable ?? steps.some(step => step.optional);
            const skippedCount = steps.filter(step => step.state === "skip").length;
            if (skipLegend) skipLegend.hidden = !hasOptional;
            if (hideBtn) {
                hideBtn.hidden = !hasOptional;
                hideBtn.classList?.toggle("is-active", hideSkipped);
                hideBtn.setAttribute("aria-pressed", String(hideSkipped));
                hideBtn.textContent = hideSkipped
                    ? `显示全部步骤（已隐藏 ${skippedCount} 项）`
                    : `隐藏跳过步骤（${skippedCount}）`;
            }
            const visible = visibleList(steps);
            if (!visible.some(step => step.key === activeStep)) {
                activeStep = visible[0]?.key || steps[0].key;
            }
            const hasRows = !hideSkipped && visible.some(step => step.row === 2);
            const cols = Number(section.dataset?.flowCols || visible.length) || visible.length;
            const nextKey = `${hideSkipped ? "compact" : hasRows ? "two" : `row:${cols}`}:${visible.map(s => s.key).join(",")}`;
            if (layoutKey !== nextKey) {
                layoutKey = nextKey;
                nodeRefs.clear();
                if (hideSkipped) {
                    const grid = document.createElement("div");
                    grid.className = "classify-flow-grid is-compact";
                    visible.forEach((step, idx) => {
                        const next = visible[idx + 1];
                        grid.append(buildCell(step, Boolean(next), Boolean(next?.dashedIncoming)));
                    });
                    canvas.replaceChildren(grid);
                } else if (hasRows) {
                    const rowClass = cols >= 2 && cols < 4
                        ? `classify-flow-grid task-flow-cols-${cols}`
                        : "classify-flow-grid";
                    const row1 = document.createElement("div");
                    row1.className = rowClass;
                    const list1 = visible.filter(step => (step.row || 1) === 1);
                    list1.forEach((step, idx) => {
                        const next = list1[idx + 1];
                        row1.append(buildCell(step, Boolean(next), Boolean(next?.dashedIncoming)));
                    });
                    const row2 = document.createElement("div");
                    row2.className = rowClass;
                    const list2 = visible.filter(step => step.row === 2);
                    list2.forEach((step, idx) => {
                        const next = list2[idx + 1];
                        row2.append(buildCell(step, Boolean(next), Boolean(next?.dashedIncoming)));
                    });
                    canvas.replaceChildren(row1, buildTurn(), row2);
                } else {
                    const grid = document.createElement("div");
                    grid.className = `classify-flow-grid task-flow-cols-${Math.min(Math.max(visible.length, 2), 4)}`;
                    visible.forEach((step, idx) => {
                        const next = visible[idx + 1];
                        grid.append(buildCell(step, Boolean(next), Boolean(next?.dashedIncoming)));
                    });
                    canvas.replaceChildren(grid);
                }
            }
            for (const step of visible) {
                const ref = nodeRefs.get(step.key);
                if (!ref) continue;
                ref.button.dataset.state = step.state;
                ref.button.setAttribute("aria-selected", String(activeStep === step.key));
                ref.tag.className = `classify-node-tag ${step.tagClass || ""}`.trim();
                if (ref.tag.textContent !== step.tag) ref.tag.textContent = step.tag;
                if (ref.val.textContent !== step.val) ref.val.textContent = step.val;
            }
            const curIndex = visible.findIndex(step => step.key === activeStep);
            const cur = visible[curIndex] || visible[0];
            const prev = curIndex > 0 ? visible[curIndex - 1] : null;
            const next = curIndex >= 0 && curIndex < visible.length - 1 ? visible[curIndex + 1] : null;
            if (pill && cur) {
                pill.textContent = `第 ${cur.idx} 步`;
                pill.classList?.toggle("is-warn", cur.state === "missing");
            }
            if (title && cur) {
                title.textContent = cur.name;
            }
            if (resetBtn && cur) {
                const canReset = Boolean(cur.canReset);
                resetBtn.hidden = !canReset;
                resetBtn.textContent = cur.resetLabel || (cur.optional ? "恢复跳过" : "恢复默认");
            }
            if (prevBtn) {
                prevBtn.disabled = !prev;
                prevBtn.title = prev ? `上一步：${prev.name}` : "";
            }
            if (nextBtn) {
                nextBtn.disabled = !next;
                nextBtn.title = next ? `下一步：${next.name}` : "";
            }
            for (const panel of stage.querySelectorAll("[data-flow-panel]")) {
                const active = panel.dataset?.flowPanel === activeStep;
                panel.hidden = !active;
                panel.inert = !active;
            }
        }

        function moveStep(delta) {
            const visible = visibleList(lastSteps);
            const index = visible.findIndex(step => step.key === activeStep);
            const target = visible[index + delta];
            if (!target) return;
            closeDrawers();
            activeStep = target.key;
            render(lastSteps);
            options.onStepChange?.(activeStep);
        }

        hideBtn?.addEventListener("click", () => {
            closeDrawers();
            hideSkipped = !hideSkipped;
            render(lastSteps);
            options.onStepChange?.(activeStep);
        });
        prevBtn?.addEventListener("click", () => moveStep(-1));
        nextBtn?.addEventListener("click", () => moveStep(1));
        resetBtn?.addEventListener("click", () => {
            closeDrawers();
            options.onReset?.(activeStep);
        });

        /** @param {string} [initialKey] @returns {void} */
        function resetView(initialKey) {
            closeDrawers();
            hideSkipped = false;
            if (initialKey) activeStep = initialKey;
            else if (options.initialStep) activeStep = options.initialStep;
            else if (lastSteps[0]?.key) activeStep = lastSteps[0].key;
        }

        /** @param {string} key @returns {void} */
        function setStep(key) {
            if (!key) return;
            closeDrawers();
            hideSkipped = false;
            activeStep = key;
            if (lastSteps.length) render(lastSteps);
        }

        /** @param {HTMLElement | null} field @returns {boolean} */
        function revealField(field) {
            const panel = field?.closest?.("[data-flow-panel]");
            const key = panel?.dataset?.flowPanel;
            if (!key) return false;
            closeDrawers();
            hideSkipped = false;
            activeStep = key;
            if (lastSteps.length) render(lastSteps);
            return true;
        }

        return {
            render,
            resetView,
            setStep,
            revealField,
            closeDrawers,
            getStep: () => activeStep
        };
    }

    window.StowlingTaskFlow = Object.freeze({create});
})();

// Persistent local draft staging for incomplete tasks (survives task switching & page navigation).
(() => {
    "use strict";

    const STORAGE_KEY = "stowling:task-drafts:v1";
    const handlers = new Map();
    let memoryStore = [];

    /** @returns {Array<object>} */
    function readStore() {
        try {
            const storage = window.localStorage;
            if (!storage || typeof storage.getItem !== "function") {
                return [...memoryStore];
            }
            const raw = storage.getItem(STORAGE_KEY);
            if (!raw) return [];
            const parsed = JSON.parse(raw);
            return Array.isArray(parsed)
                ? parsed.filter(item => item && typeof item.id === "string" && typeof item.type === "string")
                : [];
        } catch {
            return [...memoryStore];
        }
    }

    /** @param {Array<object>} items @returns {void} */
    function writeStore(items) {
        memoryStore = [...items];
        try {
            window.localStorage?.setItem?.(STORAGE_KEY, JSON.stringify(items));
        } catch {
            // Fall back to in-memory store when storage is unavailable.
        }
    }

    /** @returns {void} */
    function notify() {
        if (typeof document !== "undefined" && typeof document.dispatchEvent === "function"
                && typeof CustomEvent === "function") {
            document.dispatchEvent(new CustomEvent("stowling:task-drafts-changed", {
                detail: {drafts: readStore()}
            }));
        }
    }

    /** @param {string} type @returns {string} */
    function newId(type) {
        return `draft:${type}:${Date.now()}:${Math.random().toString(36).slice(2, 6)}`;
    }

    /** @returns {Array<object>} */
    function list() {
        return readStore().sort((a, b) => Number(b.updatedAt || 0) - Number(a.updatedAt || 0));
    }

    /** @param {string} id @returns {object | null} */
    function get(id) {
        if (!id) return null;
        return readStore().find(item => item.id === id) || null;
    }

    /** @param {object} record @returns {object | null} */
    function save(record) {
        if (!record?.id || !record?.type) return null;
        const items = readStore().filter(item => item.id !== record.id);
        const entry = {
            id: String(record.id),
            type: String(record.type),
            name: String(record.name || "草稿任务"),
            kindLabel: String(record.kindLabel || "任务"),
            missingText: String(record.missingText || ""),
            data: record.data || {},
            updatedAt: Date.now()
        };
        items.unshift(entry);
        writeStore(items);
        notify();
        return entry;
    }

    /** @param {string} id @returns {boolean} */
    function remove(id) {
        if (!id) return false;
        const items = readStore();
        const next = items.filter(item => item.id !== id);
        if (next.length === items.length) return false;
        writeStore(next);
        notify();
        return true;
    }

    /** @param {string} type @param {object} handler @returns {void} */
    function register(type, handler) {
        if (!type || !handler) return;
        handlers.set(type, handler);
    }

    /** @param {string} id @param {{locateMissing?: boolean}} [options] @returns {boolean} */
    function open(id, options = {}) {
        const draft = get(id);
        if (!draft) return false;
        const handler = handlers.get(draft.type);
        if (!handler || typeof handler.open !== "function") return false;
        handler.open(draft, options);
        return true;
    }

    /** @param {string} id @returns {boolean} */
    function discard(id) {
        const draft = get(id);
        if (draft) {
            const handler = handlers.get(draft.type);
            handler?.discard?.(id);
        }
        return remove(id);
    }

    window.StowlingTaskDrafts = Object.freeze({
        newId, list, get, save, remove, register, open, discard
    });
})();
