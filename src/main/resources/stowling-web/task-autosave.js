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
            return await send(payload);
        } catch (error) {
            if (!rebase || error.status !== 409 || error.code !== "revision_conflict") throw error;
            return send({...payload, revision: await rebase()});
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

        function disclose(button, body, open, name) {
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
                    detail: {source, button, body, open: Boolean(open), name: name || ""}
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

        function switchDraft(dirty) {
            if (dirty && !window.confirm("当前修改尚未保存，切换任务会丢弃修改。继续？")) return false;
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
