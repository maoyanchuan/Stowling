(() => {
    "use strict";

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
        monitorActions: document.getElementById("hero-monitor-actions"),
        configActions: document.getElementById("hero-config-actions"),
        backMonitor: document.getElementById("hero-back-monitor"),
        monitorView: document.getElementById("hero-monitor-view"),
        configView: document.getElementById("hero-config-view"),
        quickTabs: document.getElementById("hero-quick-tabs"),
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
        active: null, // { source, button, body, card, name, taskId, isDraft }
        runs: [],
        queue: [],
        filter: "all",
        search: "",
        syncQueued: false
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
        return Array.from(cardGrid.querySelectorAll(".move-task-list > article.pickup-task-module"));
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
    function setStageMode(mode) {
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
                el.modeConfig.textContent = `任务配置 · ${name}`;
            }
        }
        if (isConfig && el.heroBody) {
            el.heroBody.scrollTop = 0;
        }
        syncEditingCardHighlight();
        renderQuickTabs();
        renderRecentRecords();
    }

    /** @returns {void} */
    function syncEditingCardHighlight() {
        const activeCard = state.active?.card || null;
        for (const card of savedCards()) {
            const editing = card === activeCard && stage.dataset.mode === "config";
            card.classList.toggle("is-stage-editing", editing);
            const hint = card.querySelector(".task-card-d4-hint");
            const nextHint = editing ? "正在配置" : "点击配置";
            if (hint && hint.textContent !== nextHint) hint.textContent = nextHint;
        }
    }

    /** @returns {void} */
    function renderQuickTabs() {
        if (!el.quickTabs) return;
        const cards = savedCards();
        el.quickTabs.replaceChildren();
        if (cards.length === 0) return;
        const label = document.createElement("span");
        label.className = "hero-cfg-tabs-label";
        label.textContent = "快速切换：";
        el.quickTabs.append(label);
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

    /** @returns {void} */
    function renderRecentRecords() {
        if (!state.active || stage.dataset.mode !== "config") {
            if (el.otherRecent) el.otherRecent.hidden = true;
            return;
        }
        const records = activeTaskRuns();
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
    function enhanceCardsAndFilter() {
        const cards = savedCards();
        let shownCount = 0;
        const query = state.search.toLowerCase();

        for (const card of cards) {
            const active = isCardActive(card);
            const kindLabel = cardKindLabel(card);
            const titleText = cardTitle(card);
            const resultEl = card.querySelector(":scope > .move-task-result");
            const timingEl = card.querySelector(":scope > .refresh-task-timing");
            const summaryText = String(
                timingEl?.textContent || resultEl?.textContent || ""
            ).trim();

            card.classList.toggle("is-card-active", active);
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
            const metaText = `${kindLabel} · ${stateLabel}`;
            if (kindNode && kindNode.textContent !== metaText) kindNode.textContent = metaText;
            const hintNode = foot.querySelector(".task-card-d4-hint");
            const editing = state.active?.card === card && stage.dataset.mode === "config";
            const nextHint = editing ? "正在配置" : "点击配置";
            if (hintNode && hintNode.textContent !== nextHint) hintNode.textContent = nextHint;

            let visible = true;
            if (state.filter === "active" && !active) visible = false;
            if (state.filter === "idle" && active) visible = false;
            if (visible && query) {
                const hay = `${titleText} ${kindLabel} ${summaryText}`.toLowerCase();
                if (!hay.includes(query)) visible = false;
            }
            card.classList.toggle("is-filtered-out", !visible);
            if (visible) shownCount += 1;
        }

        if (el.filterEmpty) {
            const hasSaved = cards.length > 0;
            const filtering = state.filter !== "all" || Boolean(query);
            el.filterEmpty.hidden = !(hasSaved && filtering && shownCount === 0);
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
            renderQuickTabs();
            renderRecentRecords();
        }
    }

    let progressObserver = null;
    let cardGridObserver = null;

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
            mountBody(card, body);
            state.active = {
                source,
                button,
                body,
                card,
                name: name || cardTitle(card),
                taskId: card.dataset.taskId || "",
                isDraft
            };
            setStageMode("config");
            return;
        }

        if (state.active?.body === body) {
            restoreBody(body);
            state.active = null;
            setStageMode("monitor");
        } else if (portals.has(body)) {
            restoreBody(body);
        }
    });

    // Receive live runs from tasks.js for "本任务最近记录"
    document.addEventListener("stowling:task-runs-updated", (event) => {
        state.runs = Array.isArray(event.detail?.runs) ? event.detail.runs : [];
        state.queue = Array.isArray(event.detail?.queue) ? event.detail.queue : [];
        syncSlimRunBar();
        renderRecentRecords();
        scheduleSync();
    });

    for (const evtName of ["stowling:refresh-task-status", "stowling:task-switch-changed", "stowling:auto-task-count"]) {
        document.addEventListener(evtName, () => scheduleSync());
    }

    cardGrid.addEventListener("change", () => scheduleSync());

    // Clicking anywhere on a saved card in the 3-column grid opens it in the Hero Stage
    cardGrid.addEventListener("click", (event) => {
        const target = event.target;
        if (!(target instanceof Element)) return;
        if (target.closest("input, button, a, label, select, textarea, summary, details, .task-switch-help, .craft-restock-result")) {
            return;
        }
        const card = target.closest("article.pickup-task-module");
        if (!card) return;
        const expand = card.querySelector(".pickup-task-expand");
        if (expand && !expand.disabled) expand.click();
    });

    // Mode switching & back-to-monitor controls
    el.modeMonitor?.addEventListener("click", () => closeActiveTask());
    el.backMonitor?.addEventListener("click", () => closeActiveTask());
    el.slimBar?.addEventListener("click", () => closeActiveTask());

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
            attributeFilter: ["checked", "disabled", "hidden", "data-task-kind"]
        });
        if (el.selectionPanel) {
            new MutationObserver(() => scheduleSync()).observe(el.selectionPanel, {
                subtree: true, attributes: true, attributeFilter: ["disabled", "hidden"]
            });
        }
    }

    syncSlimRunBar();
    progressObserver?.takeRecords();
    runSyncedEnhance();
})();
