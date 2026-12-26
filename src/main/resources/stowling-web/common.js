(() => {
    "use strict";

    const THEME_KEY = "stowling.theme";
    const SIDEBAR_KEY = "stowling.sidebar";
    const SHELL_STATE_KEY = "stowling.shell-state";
    const webVersion = document.body?.dataset?.web;
    const templates = new Map();
    const pageExtras = "body > template, body > [data-page-extra]";
    let lifetime = new AbortController();
    let navigating = false;
    let queuedPage = null;
    let shellReady = false;
    let writes = 0;
    let earlyStatus;
    let syncScope = "";
    let pausedSnapshot;
    const reads = new Map();
    const pendingReads = new Set();
    const previews = new Map();
    const guards = new Set();
    const iconCache = new Map();
    const SYNC_CHANNEL_NAME = "stowling.sync.v1";
    const SYNC_LEADER_KEY = "stowling.sync.leader.v1";
    const SYNC_LEASE_TTL_MS = 12000;
    const SYNC_LEASE_RENEW_MS = 4000;
    const SYNC_WATCHDOG_MS = 5000;
    const SSE_BACKOFF_MS = Object.freeze([2000, 4000, 8000, 15000, 30000]);
    const NAV_ITEMS = Object.freeze([
        { page: "dashboard", href: "/index.html", label: "状态概览" },
        { page: "coordinates", href: "/coordinates.html", label: "坐标管理" },
        { page: "tasks", href: "/tasks.html", label: "任务管理" },
        { page: "backpack", href: "/backpack.html", label: "背包管理" },
        { page: "storage", href: "/storage.html", label: "库存管理" }
    ]);
    const ADMIN_NAV_ITEM = Object.freeze({
        page: "accounts",
        href: "/accounts.html",
        label: "账号管理"
    });
    const NAV_ICON_PATHS = Object.freeze({
        dashboard: "M3 13h8V3H3v10Zm10 8h8V11h-8v10ZM3 21h8v-6H3v6Zm10-18v6h8V3h-8Z",
        coordinates: "M19 10c0 5-7 11-7 11S5 15 5 10a7 7 0 1 1 14 0ZM14 10a2 2 0 1 1-4 0 2 2 0 1 1 4 0Z",
        tasks: "m3 6 1.5 1.5L7 4.5M10 6h10M3 12l1.5 1.5L7 10.5M10 12h10M3 18l1.5 1.5L7 16.5M10 18h10",
        backpack: "M9 6V5a3 3 0 0 1 6 0v1M5 10a4 4 0 0 1 4-4h6a4 4 0 0 1 4 4v9a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2v-9Zm4 4h6",
        storage: "m3 7 9-4 9 4-9 4-9-4Zm0 5 9 4 9-4M3 17l9 4 9-4",
        accounts: "M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2M9 11a4 4 0 1 0 0-8 4 4 0 0 0 0 8Zm11 10v-2a4 4 0 0 0-3-3.87M16 3.13a4 4 0 0 1 0 7.75"
    });
    const connectedHandlers = new Set();
    const itemIcons = new Map();
    const syncWatchers = new Set();
    const syncTabId = `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`;

    let connected = false;
    let optimisticConnected = false;
    let connectBusy = false;
    let connectionFailed = false;
    let configurationUnavailable = false;
    let authState = { enabled: false, user: null };
    let enterFallbackTimer = 0;
    let syncTimer = 0;
    let syncInFlight = false;
    let syncVersionsSupported = true;
    let syncSnapshot = null;
    let syncLatestKnownSnapshot = null;
    let syncActive = false;
    let syncVisibilityBound = false;
    let syncAccessRevoked = false;
    let sseSource = null;
    let sseConnected = false;
    let sseDisabled = false;
    let sseReconnectTimer = 0;
    let sseReconnectAttempt = 0;
    let syncChannel = null;
    let isSyncLeader = false;
    let leaderSseConnected = false;
    let leaderLastSeenAt = 0;
    let leaderRenewTimer = 0;
    let leaderWatchdogTimer = 0;
    let syncUnloadBound = false;

    /** @returns {void} */
    function finishPageEnter() {
        if (enterFallbackTimer) {
            window.clearTimeout(enterFallbackTimer);
            enterFallbackTimer = 0;
        }
        const root = document.documentElement?.dataset;
        if (!root || root.pageEntering !== "true") {
            return;
        }
        const reveal = () => {
            delete root.pageEntering;
        };
        if (typeof window.requestAnimationFrame === "function") {
            window.requestAnimationFrame(reveal);
        } else {
            reveal();
        }
    }

    // Only retain pristine, static templates. Never keep live forms or account data in the DOM cache.
    function template(doc) {
        return {
            title: doc.title,
            page: doc.body.dataset.page,
            heading: doc.querySelector(".page-heading").cloneNode(true),
            scroll: doc.querySelector(".console-scroll").cloneNode(true),
            extras: Array.from(doc.querySelectorAll(pageExtras), node => node.cloneNode(true)),
            styles: Array.from(doc.querySelectorAll('link[rel="stylesheet"]'), node => node.href),
            scripts: Array.from(doc.querySelectorAll("script[src]"), node => node.src)
                .filter(src => !["/theme.js", "/common.js"].includes(new URL(src).pathname))
        };
    }

    function cancelReads() {
        for (const controller of pendingReads) {
            controller.abort(new ApiError("已离开页面", 0, "page_left"));
        }
        pendingReads.clear();
        reads.clear();
    }

    function loadAsset(url, style = false) {
        return new Promise((resolve, reject) => {
            const node = document.createElement(style ? "link" : "script");
            if (style) {
                node.rel = "stylesheet";
                node.href = url;
            } else {
                node.async = false;
                node.src = url;
                node.dataset.pageScript = "true";
            }
            node.onload = resolve;
            node.onerror = reject;
            document.head.append(node);
        });
    }

    function preconnect() {
        // Start authentication in parallel with loading this page's code.
        earlyStatus = request("/v1/status");
        earlyStatus.catch(() => {});
    }

    function safeToLeave() {
        return !writes && Array.from(guards).every(guard => guard());
    }

    async function navigate(item, back = false) {
        if (navigating) return;
        navigating = true;
        const old = document.querySelector(".console-scroll");
        old.inert = true;
        old.setAttribute("aria-busy", "true");
        setConnectionState("正在切换…");
        stopSyncCoordinator();
        cancelReads();
        lifetime.abort();
        guards.clear();
        connectedHandlers.clear();
        syncWatchers.clear();
        connected = false;
        connectBusy = false;
        pausedSnapshot = null;
        syncInFlight = false;
        lifetime = new AbortController();
        preconnect();
        try {
            let next = templates.get(item.page);
            if (!next) {
                const response = await fetch(item.href, {signal: AbortSignal.timeout(12000)});
                if (!response.ok || response.redirected) throw new Error("无法切换页面");
                const doc = new DOMParser().parseFromString(await response.text(), "text/html");
                if (doc.body.dataset.web !== webVersion || doc.body.dataset.page !== item.page) {
                    throw new Error("网页版本已变化");
                }
                next = template(doc);
                templates.set(item.page, next);
            }
            if (queuedPage && queuedPage.page !== item.page) return;
            const styles = Array.from(document.querySelectorAll('link[rel="stylesheet"]'));
            await Promise.all(next.styles.filter(url => !styles.some(node => node.href === url))
                .map(url => loadAsset(url, true)));
            if (!back) history.pushState(null, "", item.href);
            document.title = next.title;
            for (const node of styles) if (!next.styles.includes(node.href)) node.remove();
            for (const node of document.querySelectorAll(pageExtras + ", script[data-page-script]")) node.remove();
            document.body.dataset.page = next.page;
            document.body.toggleAttribute("data-coordinate-editor", next.page === "coordinates");
            delete document.body.dataset.canvasFullscreen;
            document.body.prepend(...next.extras.map(node => node.cloneNode(true)));
            document.querySelector(".page-heading").replaceWith(next.heading.cloneNode(true));
            old.replaceWith(next.scroll.cloneNode(true));
            document.querySelector("#toast-region")?.replaceChildren();
            mountNavigation();
            await Promise.all(next.scripts.map(src => loadAsset(src)));
            if (next.page === "tasks") mountPage("tasks");
        } catch {
            window.location.replace(queuedPage?.href || item.href);
            queuedPage = null;
        } finally {
            navigating = false;
            const target = queuedPage;
            queuedPage = null;
            if (target && target.page !== item.page && safeToLeave()) void navigate(target);
        }
    }

    // Standalone pages still use full document navigation.
    function bindPageFadeNavigation() {
        const PAGE_FADE_KEY = "stowling.page-fade";
        let pendingNavTimer = 0;
        const nav = document.querySelector("#app-nav");
        if (!nav || nav.dataset?.fadeBound === "true") {
            return;
        }
        if (nav.dataset) {
            nav.dataset.fadeBound = "true";
        }
        nav.addEventListener("click", (event) => {
            if (event.defaultPrevented || event.button !== 0
                    || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) {
                return;
            }
            const link = event.target?.closest?.("a.workspace-nav-link[href]");
            if (!link) {
                return;
            }
            const targetHref = link.getAttribute?.("href") || link.href || "";
            if (!targetHref) {
                return;
            }
            const targetPage = link.dataset?.page || "";
            const currentPage = String(document.body.dataset.page || "");
            if (targetPage && targetPage === currentPage && !pendingNavTimer) {
                return;
            }
            event.preventDefault();
            for (const item of Array.from(nav.children || [])) {
                const active = item === link;
                item.classList?.toggle("active", active);
                if (active) {
                    item.setAttribute?.("aria-current", "page");
                } else {
                    item.removeAttribute?.("aria-current");
                }
            }
            const reduced = typeof window.matchMedia === "function"
                && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
            try {
                if (!reduced) {
                    window.sessionStorage?.setItem(PAGE_FADE_KEY, "1");
                }
            } catch {
                // Ignore storage errors when session storage is blocked.
            }
            if (pendingNavTimer) {
                window.clearTimeout(pendingNavTimer);
                pendingNavTimer = 0;
            }
            if (reduced) {
                window.location?.assign?.(targetHref);
                return;
            }
            if (document.documentElement?.dataset) {
                document.documentElement.dataset.pageLeaving = "true";
            }
            pendingNavTimer = window.setTimeout(() => {
                pendingNavTimer = 0;
                window.location?.assign?.(targetHref);
            }, 80);
        });
    }

    function bindPageNavigation() {
        window.addEventListener("pagehide", () => {
            cancelReads();
            stopSyncCoordinator();
        });
        window.addEventListener("pageshow", event => {
            if (event.persisted) window.location.reload();
        });
        if (!webVersion || !NAV_ITEMS.some(item => item.page === document.body.dataset.page)) {
            bindPageFadeNavigation();
            return;
        }
        document.addEventListener("click", event => {
            if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey
                    || event.shiftKey || event.altKey) return;
            const link = event.target.closest("a[href]");
            if (!link || link.target || link.hasAttribute("download")) return;
            const item = NAV_ITEMS.find(entry => entry.href === link.getAttribute("href"));
            if (!item) return;
            if (navigating || writes) {
                event.preventDefault();
                if (writes) showToast("正在保存，请稍后切换。");
                else queuedPage = item;
                return;
            }
            if (!safeToLeave()) return; // Keep the browser's unsaved-draft confirmation.
            event.preventDefault();
            if (item.page !== document.body.dataset.page) void navigate(item);
        });
        window.addEventListener("popstate", () => {
            const item = NAV_ITEMS.find(entry => entry.href === location.pathname
                || (entry.page === "dashboard" && location.pathname === "/"));
            if (!item || item.page === document.body.dataset.page) return;
            if (navigating || !safeToLeave()) {
                const current = NAV_ITEMS.find(entry => entry.page === document.body.dataset.page);
                history.pushState(null, "", current.href);
                showToast("请先完成当前操作再切换。");
                return;
            }
            void navigate(item, true);
        });
    }

    /** @returns {{ auth?: { enabled: boolean, user: object | null }, connected?: boolean } | null} */
    function readShellSnapshot() {
        try {
            const raw = window.sessionStorage?.getItem(SHELL_STATE_KEY);
            if (!raw) {
                return null;
            }
            const parsed = JSON.parse(raw);
            return parsed && typeof parsed === "object" ? parsed : null;
        } catch {
            return null;
        }
    }

    /** @param {{ auth: { enabled: boolean, user: object | null }, connected: boolean } | null} snapshot @returns {void} */
    function writeShellSnapshot(snapshot) {
        try {
            if (!window.sessionStorage) {
                return;
            }
            if (!snapshot) {
                window.sessionStorage.removeItem(SHELL_STATE_KEY);
                return;
            }
            window.sessionStorage.setItem(SHELL_STATE_KEY, JSON.stringify(snapshot));
        } catch {
            // Keep navigation working when session storage is unavailable.
        }
    }

    class ApiError extends Error {
        /**
         * @param {string} message
         * @param {number} status
         * @param {string} code
         * @param {object | null} details
         */
        constructor(message, status = 0, code = "", details = null) {
            super(message);
            this.name = "ApiError";
            this.status = status;
            this.code = code;
            this.details = details;
        }
    }

    /**
     * @param {string} tag
     * @param {string} className
     * @param {string} text
     * @returns {HTMLElement}
     */
    function element(tag, className = "", text = "") {
        const node = document.createElement(tag);
        if (className) {
            node.className = className;
        }
        if (text) {
            node.textContent = text;
        }
        return node;
    }

    /**
     * @param {string} path
     * @param {RequestInit} options
     * @returns {Promise<unknown>}
     */
    function request(path, options = {}) {
        const method = String(options.method || "GET").toUpperCase();
        const controller = new AbortController();
        if (method !== "GET") {
            writes++;
            for (const entry of reads.values()) entry.stale = true;
            return fetchJson(path, options, controller).finally(() => { writes--; });
        }
        const key = JSON.stringify([path, options.headers || {}, options.view || ""]);
        const previous = reads.get(key);
        if (previous && !previous.stale) return previous.promise.then(value => clone(value));
        pendingReads.add(controller);
        const promise = fetchJson(path, options, controller).finally(() => {
            pendingReads.delete(controller);
            if (reads.get(key)?.controller === controller) reads.delete(key);
        });
        reads.set(key, {controller, promise});
        return promise;
    }

    async function fetchJson(path, options, controller) {
        const timeout = window.setTimeout(() => controller.abort(), 12000);
        const headers = new Headers(options.headers || {});
        headers.set("Accept", "application/json");
        if (options.view) headers.set("X-Stowling-View", options.view);
        else if (syncScope && path === "/v1/sync-versions") headers.set("X-Stowling-View", syncScope);
        const method = String(options.method || "GET").toUpperCase();
        if (method !== "GET" && method !== "HEAD") {
            headers.set("X-Stowling-Client", "web");
        }
        try {
            const response = await fetch(path, {
                ...options,
                headers,
                signal: controller.signal,
                cache: "no-store"
            });
            const text = await response.text();
            controller.signal.throwIfAborted();
            if (webVersion && path === "/v1/status" && response.headers?.get("X-Stowling-Web")
                    && response.headers.get("X-Stowling-Web") !== webVersion) {
                window.location.reload();
                throw new Error("网页版本已更新");
            }
            let payload = null;
            if (text) {
                try {
                    payload = JSON.parse(text);
                } catch (error) {
                    if (response.ok) {
                        throw new ApiError("服务器返回了无法读取的数据", response.status);
                    }
                }
            }
            if (!response.ok) {
                const code = String(payload?.error?.code || "");
                const fallback = String(payload?.error?.message || statusMessage(response.status));
                if (response.status === 401 && code === "auth_required"
                        && window.location?.pathname !== "/login.html") {
                    writeShellSnapshot(null);
                    window.location.replace("/login.html");
                }
                throw new ApiError(
                    friendlyMessage(code, fallback),
                    response.status,
                    code,
                    payload?.error || null
                );
            }
            return payload;
        } catch (error) {
            if (controller.signal.reason?.code === "page_left") throw controller.signal.reason;
            if (error instanceof ApiError) {
                throw error;
            }
            if (error?.name === "AbortError") {
                throw new ApiError("请求超时，请确认游戏仍在运行");
            }
            throw new ApiError("无法连接 Stowling，请确认服务正在运行");
        } finally {
            window.clearTimeout(timeout);
        }
    }

    /** @param {string} model @returns {Promise<string | null>} */
    function itemIcon(model) {
        if (iconCache.has(model)) return Promise.resolve(iconCache.get(model));
        if (!itemIcons.has(model)) {
            itemIcons.set(model, request(`/v1/player-inventory/icons/${model}`).then(source => {
                const valid = typeof source === "string"
                    && source.startsWith("data:image/png;base64,") ? source : "";
                itemIcons.delete(model);
                if (valid) {
                    if (iconCache.size >= 512) iconCache.delete(iconCache.keys().next().value);
                    iconCache.set(model, valid);
                }
                return valid;
            }).catch(() => {
                itemIcons.delete(model);
                return null;
            }));
        }
        return itemIcons.get(model);
    }

    /**
     * @param {number} status
     * @returns {string}
     */
    function statusMessage(status) {
        const messages = new Map([
            [400, "请求未通过校验"],
            [401, "请先登录控制台"],
            [403, "当前账号没有执行此操作的权限"],
            [404, "请求的资源不存在"],
            [405, "服务器不接受此操作"],
            [409, "配置或任务状态已发生变化"],
            [413, "请求内容过大"],
            [429, "尝试次数过多，请稍后再试"]
        ]);
        return messages.get(status) || "Stowling 暂时无法完成该操作";
    }

    /**
     * @param {string} code
     * @param {string} fallback
     * @returns {string}
     */
    function friendlyMessage(code, fallback) {
        const messages = new Map([
            ["revision_conflict", "配置已被外部修改，请重新读取后再保存"],
            ["coordinate_in_use", "坐标仍被任务引用，暂不能删除"],
            ["task_run_busy", "已有任务正在运行，请完成或取消后再试"],
            ["not_found", "请求的资源不存在"],
            ["auth_required", "登录状态已失效，请重新登录"],
            ["forbidden", "当前账号没有执行此操作的权限"],
            ["running_task_protected", "普通账号不能修改或删除正在运行的任务"],
            ["csrf_required", "请求校验未通过，请刷新页面后重试"],
            ["rate_limited", "尝试次数过多，请稍后再试"],
            ["username_exists", "该用户名已存在，请更换其他用户名"],
            ["last_admin_protected", "至少需要保留一个已启用的管理员账号"],
            ["account_disabled", "该账号已被停用"],
            ["setup_completed", "管理员已完成初始化"]
        ]);
        return messages.get(code) || fallback;
    }

    function authEnabled() {
        return authState.enabled === true;
    }

    function currentUser() {
        return authState.user;
    }

    function isAdmin() {
        return !authState.enabled || authState.user?.admin === true;
    }

    /** @param {string} pageId @returns {string} */
    function pagePermission(pageId) {
        if (!authState.enabled || isAdmin()) {
            return "edit";
        }
        return String(authState.user?.permissions?.pages?.[pageId] || "none");
    }

    /** @param {string} moduleId @returns {string} */
    function taskPermission(moduleId) {
        if (!authState.enabled || isAdmin()) {
            return "edit";
        }
        return String(authState.user?.permissions?.tasks?.[moduleId] || "none");
    }

    function hasAnyTaskPermission() {
        if (!authState.enabled || isAdmin()) {
            return true;
        }
        const tasks = authState.user?.permissions?.tasks || {};
        return Object.values(tasks).some((level) => Boolean(level) && level !== "none");
    }

    /** @param {string} pageId @returns {boolean} */
    function canViewPage(pageId) {
        if (!authState.enabled) {
            return pageId !== "accounts";
        }
        if (isAdmin()) {
            return true;
        }
        if (pageId === "accounts") {
            return false;
        }
        if (pageId === "tasks") {
            return hasAnyTaskPermission();
        }
        if (pageId === "category-zones") {
            return pagePermission("coordinates") !== "none";
        }
        return pagePermission(pageId) !== "none";
    }

    /** @param {string} pageId @returns {boolean} */
    function canEditPage(pageId) {
        if (!authState.enabled || isAdmin()) {
            return true;
        }
        return pagePermission(pageId) === "edit";
    }

    /** @param {string} moduleId @returns {boolean} */
    function canViewTask(moduleId) {
        return taskPermission(moduleId) !== "none";
    }

    /** @param {string} moduleId @returns {boolean} */
    function canRunTask(moduleId) {
        const level = taskPermission(moduleId);
        return level === "run" || level === "edit";
    }

    /** @param {string} moduleId @returns {boolean} */
    function canEditTask(moduleId) {
        return taskPermission(moduleId) === "edit";
    }

    function canManageRuntime() {
        return isAdmin();
    }

    function visibleNavItems() {
        if (!authState.enabled) {
            return NAV_ITEMS;
        }
        const items = NAV_ITEMS.filter((item) => canViewPage(item.page));
        if (isAdmin()) {
            items.push(ADMIN_NAV_ITEM);
        }
        return items;
    }

    function firstAllowedHref() {
        const first = visibleNavItems()[0];
        return first ? first.href : "";
    }

    /**
     * @param {string} text
     * @param {boolean} isError
     * @returns {void}
     */
    function showToast(text, isError = false) {
        const region = document.querySelector("#toast-region");
        if (!region) {
            return;
        }
        const toast = element("div", isError ? "toast error" : "toast", text);
        region.append(toast);
        window.setTimeout(() => toast.remove(), 5000);
    }

    /**
     * @param {unknown} error
     * @param {string} context
     * @returns {void}
     */
    function handleError(error, context) {
        if (error?.code === "page_left") return;
        const message = error instanceof Error ? error.message : "未知错误";
        showToast(`${context}：${message}`, true);
    }

    /**
     * @param {string} text
     * @param {boolean} [online]
     * @returns {void}
     */
    function setConnectionState(text, online = connected) {
        const label = document.querySelector("#connection-label");
        const dot = document.querySelector("#connection-dot");
        if (label) {
            label.textContent = text;
        }
        dot?.classList.toggle("online", online);
        dot?.classList.toggle("offline", !online);
        if (!online && document.documentElement?.dataset) {
            delete document.documentElement.dataset.shellConnected;
        }
    }

    /**
     * @param {object} item
     * @param {string} activePage
     * @returns {boolean}
     */
    function navigationItemActive(item, activePage) {
        return item.page === activePage;
    }

    /**
     * @param {string} page
     * @returns {SVGElement | null}
     */
    function navigationIcon(page) {
        if (typeof document.createElementNS !== "function") {
            return null;
        }
        const pathData = NAV_ICON_PATHS[page];
        if (!pathData) {
            return null;
        }
        const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
        svg.setAttribute("aria-hidden", "true");
        svg.setAttribute("viewBox", "0 0 24 24");
        svg.setAttribute("class", "shell-icon");
        const path = document.createElementNS("http://www.w3.org/2000/svg", "path");
        path.setAttribute("d", pathData);
        svg.append(path);
        return svg;
    }

    /**
     * @param {object} item
     * @param {string} activePage
     * @returns {HTMLElement}
     */
    function navigationLink(item, activePage) {
        const link = document.createElement("a");
        link.className = "workspace-nav-link";
        link.href = item.href;
        link.dataset.page = item.page;
        link.title = item.label;
        link.setAttribute("aria-label", item.label);
        const icon = navigationIcon(item.page);
        if (icon) {
            link.append(icon, element("span", "nav-label", item.label));
        } else {
            link.textContent = item.label;
        }
        if (navigationItemActive(item, activePage)) {
            link.classList.add("active");
            link.setAttribute("aria-current", "page");
        }
        return link;
    }

    /**
     * @returns {void}
     */
    function mountNavigation() {
        const nav = document.querySelector("#app-nav");
        if (!nav) {
            return;
        }
        const activePage = String(document.body.dataset.page || "");
        const items = visibleNavItems();
        const existing = Array.from(nav.children || []);
        const matches = existing.length === items.length
            && existing.every((node, index) => node.tagName === "A"
                && node.dataset?.page === items[index].page);
        if (matches) {
            existing.forEach((link, index) => {
                const active = navigationItemActive(items[index], activePage);
                link.classList.toggle("active", active);
                if (active) {
                    link.setAttribute("aria-current", "page");
                } else {
                    link.removeAttribute?.("aria-current");
                }
            });
            return;
        }
        nav.replaceChildren();
        for (const item of items) {
            nav.append(navigationLink(item, activePage));
        }
    }

    function mountAuthControls() {
        const controls = document.querySelector(".header-controls");
        if (!controls) {
            return;
        }
        const existing = controls.querySelector("#auth-user-controls");
        if (!authState.enabled || !authState.user) {
            existing?.remove();
            return;
        }
        existing?.remove();
        const box = element("div", "auth-user-controls");
        box.id = "auth-user-controls";
        const pill = element("span", "auth-user-pill");
        pill.append(element("span", "", String(authState.user.username || "")));
        if (authState.user.admin) {
            pill.append(element("span", "auth-user-role", "管理员"));
        }
        const logout = element("button", "secondary compact auth-logout-button", "退出登录");
        logout.id = "logout-button";
        logout.type = "button";
        logout.addEventListener("click", async () => {
            logout.disabled = true;
            writeShellSnapshot(null);
            try {
                await request("/v1/auth/logout", { method: "POST" });
            } catch {
                // Redirect even if session already expired.
            } finally {
                window.location.replace("/login.html");
            }
        });
        box.append(pill, logout);
        const connection = controls.querySelector(".connection-state");
        if (connection) {
            connection.before(box);
        } else {
            controls.append(box);
        }
    }

    function showAccessDenied() {
        const host = document.querySelector("#connection-shell");
        document.querySelector("#workspace")?.setAttribute("aria-hidden", "true");
        if (!host) {
            return;
        }
        host.classList.add("connection-shell");
        host.classList.remove("connected");
        const panel = element("section", "panel auth-denied-panel");
        panel.setAttribute("aria-labelledby", "denied-title");
        const title = element("h2", "", "当前账号无权访问此页面");
        title.id = "denied-title";
        const desc = element(
            "p",
            "muted",
            "管理员尚未为此账号开放当前模块，你可以返回已授权页面或联系管理员调整权限。"
        );
        const actions = element("div", "auth-denied-actions");
        const fallbackHref = firstAllowedHref();
        if (fallbackHref) {
            const link = element("a", "button-link primary", "前往已授权页面");
            link.href = fallbackHref;
            actions.append(link);
        }
        const logout = element("button", "secondary", "切换账号");
        logout.type = "button";
        logout.addEventListener("click", async () => {
            writeShellSnapshot(null);
            try {
                await request("/v1/auth/logout", { method: "POST" });
            } catch {
                // Ignore logout errors.
            } finally {
                window.location.replace("/login.html");
            }
        });
        actions.append(logout);
        panel.append(title, desc, actions);
        host.replaceChildren(panel);
    }

    /**
     * @param {string} message
     * @returns {void}
     */
    function showConnectionLoading(message = "正在载入控制台…") {
        const host = document.querySelector("#connection-shell");
        if (!host) {
            return;
        }
        host.classList.add("connection-shell");
        host.classList.remove("connected");
        const loading = element("p", "route-loading", message);
        loading.setAttribute("role", "status");
        host.replaceChildren(loading);
    }

    /**
     * @param {string} message
     * @returns {void}
     */
    function showConnectionFailure(message) {
        const host = document.querySelector("#connection-shell");
        if (!host) {
            return;
        }
        host.classList.add("connection-shell");
        host.classList.remove("connected");
        const panel = element("section", "panel connection-panel");
        panel.setAttribute("aria-labelledby", "connection-title");
        const heading = element("div", "panel-heading");
        const title = element("h2", "", "无法连接到 Stowling");
        title.id = "connection-title";
        heading.append(title);
        const description = element("p", "muted", message);
        const reconnect = element("button", "primary", "重新连接");
        reconnect.id = "reconnect-button";
        reconnect.type = "button";
        reconnect.addEventListener("click", () => {
            void connectConsole();
        });
        panel.append(heading, description, reconnect);
        host.replaceChildren(panel);
    }

    /**
     * @param {object} status
     * @returns {void}
     */
    function renderConfigurationStatus(status) {
        const workspace = document.querySelector("#workspace");
        if (!workspace) {
            return;
        }
        configurationUnavailable = status?.state === "CONFIG_INVALID";
        workspace.classList.toggle("config-unavailable", configurationUnavailable);
        workspace.querySelector("#configuration-status")?.remove();
        if (!configurationUnavailable && !status?.configurationNotice) {
            return;
        }
        const panel = element("section", "panel");
        panel.id = "configuration-status";
        panel.setAttribute("role", configurationUnavailable ? "alert" : "status");
        if (!configurationUnavailable) {
            panel.textContent = status.configurationNotice;
            const nav = workspace.querySelector("#app-nav");
            if (nav) {
                nav.after(panel);
            } else {
                workspace.prepend(panel);
            }
            return;
        }
        panel.append(
            element("h2", "", "配置需要修正"),
            element("p", "", "自动化已暂停。请备份下列文件，按提示修正后重启 Minecraft。")
        );
        const errors = element("div", "config-errors");
        const list = element("ul");
        for (const issue of status.configurationIssues ?? []) {
            const item = element("li");
            item.append(
                element("code", "", issue.file),
                element("div", "", issue.detail)
            );
            list.append(item);
        }
        errors.append(list);
        panel.append(errors);
        const nav = workspace.querySelector("#app-nav");
        if (nav) {
            nav.after(panel);
        } else {
            workspace.prepend(panel);
        }
    }

    /**
     * @returns {Promise<void>}
     */
    async function connectConsole() {
        if (connectBusy) {
            return;
        }
        const scope = lifetime;
        connectBusy = true;
        if (!optimisticConnected) {
            setConnectionState("正在连接…");
        }
        if (connectionFailed) {
            showConnectionLoading("正在连接 Stowling…");
        }
        try {
            const pending = earlyStatus;
            earlyStatus = null;
            const status = await (pending || request("/v1/status"));
            if (scope.signal.aborted) return;
            const nextAuth = status?.auth?.enabled === true
                ? { enabled: true, user: status.auth.user || null }
                : { enabled: false, user: null };
            const authChanged = JSON.stringify(nextAuth) !== JSON.stringify(authState);
            if (authChanged) {
                previews.clear();
                iconCache.clear();
            }
            authState = nextAuth;
            if (authChanged || (authState.enabled && !document.querySelector("#auth-user-controls"))) {
                mountNavigation();
                mountAuthControls();
            }
            const currentPage = String(document.body.dataset.page || "");
            if (authState.enabled && currentPage && !canViewPage(currentPage)) {
                const fallbackHref = firstAllowedHref();
                if (currentPage === "dashboard" && fallbackHref && fallbackHref !== "/index.html") {
                    window.location.replace(fallbackHref);
                    return;
                }
                connected = true;
                optimisticConnected = false;
                connectionFailed = false;
                writeShellSnapshot({ auth: authState, connected: true });
                setConnectionState("已连接");
                showAccessDenied();
                return;
            }
            connected = true;
            syncAccessRevoked = false;
            sseDisabled = false;
            optimisticConnected = false;
            connectionFailed = false;
            writeShellSnapshot({ auth: authState, connected: true });
            renderConfigurationStatus(status);
            setConnectionState("已连接");
            document.querySelector("#workspace")?.setAttribute("aria-hidden", "false");
            document.querySelector("#connection-shell")?.classList.add("connected");
            if (!configurationUnavailable) {
                const usePush = Boolean(getEventSourceCtor()) && !sseDisabled;
                const baselinePromise = syncWatchers.size > 0 && !usePush
                    ? runSyncCheck({ primeOnly: true })
                    : null;
                await Promise.allSettled(
                    Array.from(connectedHandlers, (handler) => Promise.resolve().then(() => handler(status)))
                );
                if (baselinePromise) {
                    await baselinePromise;
                }
                if (!scope.signal.aborted) startSyncCoordinator();
            }
        } catch (error) {
            if (scope.signal.aborted) return;
            stopSyncCoordinator();
            connected = false;
            optimisticConnected = false;
            connectionFailed = true;
            writeShellSnapshot(null);
            setConnectionState("未连接");
            document.querySelector("#workspace")?.setAttribute("aria-hidden", "true");
            renderConfigurationStatus(null);
            const message = error instanceof Error
                ? error.message
                : "无法连接 Stowling，请确认服务正在运行";
            showConnectionFailure(message);
            handleError(error, "连接失败");
        } finally {
            if (scope === lifetime) {
                connectBusy = false;
                finishPageEnter();
            }
        }
    }

    /**
     * @param {() => void | Promise<void>} handler
     * @returns {void}
     */
    function onConnected(handler) {
        connectedHandlers.add(handler);
    }

    /**
     * @returns {boolean}
     */
    function isConnected() {
        return connected && !configurationUnavailable;
    }

    /** @returns {boolean} */
    function isPageHidden() {
        return typeof document !== "undefined" && document.visibilityState === "hidden";
    }

    /** @returns {typeof EventSource | null} */
    function getEventSourceCtor() {
        if (typeof window !== "undefined" && typeof window.EventSource === "function") {
            return window.EventSource;
        }
        if (typeof EventSource === "function") {
            return EventSource;
        }
        return null;
    }

    /** @returns {typeof BroadcastChannel | null} */
    function getBroadcastChannelCtor() {
        if (typeof window !== "undefined" && typeof window.BroadcastChannel === "function") {
            return window.BroadcastChannel;
        }
        if (typeof BroadcastChannel === "function") {
            return BroadcastChannel;
        }
        return null;
    }

    /** @returns {{ tabId: string, expiresAt: number } | null} */
    function readSyncLeaderLease() {
        try {
            const raw = window.localStorage?.getItem(SYNC_LEADER_KEY + syncScope);
            if (!raw) {
                return null;
            }
            const parsed = JSON.parse(raw);
            if (parsed && typeof parsed.tabId === "string" && Number.isFinite(parsed.expiresAt)) {
                return parsed;
            }
            return null;
        } catch {
            return null;
        }
    }

    /** @param {number} expiresAt @returns {boolean} */
    function writeSyncLeaderLease(expiresAt) {
        try {
            if (!window.localStorage) {
                return false;
            }
            window.localStorage.setItem(SYNC_LEADER_KEY + syncScope, JSON.stringify({
                tabId: syncTabId,
                expiresAt
            }));
            const check = readSyncLeaderLease();
            return check?.tabId === syncTabId;
        } catch {
            return false;
        }
    }

    /** @returns {void} */
    function clearOwnLeaderLease() {
        try {
            const current = readSyncLeaderLease();
            if (current?.tabId === syncTabId) {
                window.localStorage?.removeItem(SYNC_LEADER_KEY + syncScope);
            }
        } catch {
            // Ignore storage errors during unload.
        }
    }

    /** @param {object} message @returns {void} */
    function postSyncMessage(message) {
        if (!syncChannel) {
            return;
        }
        try {
            syncChannel.postMessage(message);
        } catch {
            // Ignore closed channel errors.
        }
    }

    /** @returns {boolean} */
    function isPushHealthy() {
        if (sseDisabled || syncAccessRevoked || !isConnected()) {
            return false;
        }
        if (isSyncLeader) {
            return sseConnected;
        }
        return syncChannel !== null
            && leaderSseConnected
            && (Date.now() - leaderLastSeenAt) < SYNC_LEASE_TTL_MS;
    }

    /** @returns {void} */
    function clearSyncTimer() {
        if (syncTimer && typeof window.clearTimeout === "function") {
            window.clearTimeout(syncTimer);
        }
        syncTimer = 0;
    }

    /** @returns {void} */
    function clearSseReconnectTimer() {
        if (sseReconnectTimer && typeof window.clearTimeout === "function") {
            window.clearTimeout(sseReconnectTimer);
        }
        sseReconnectTimer = 0;
    }

    /** @returns {void} */
    function clearLeaderTimers() {
        if (leaderRenewTimer && typeof window.clearTimeout === "function") {
            window.clearTimeout(leaderRenewTimer);
        }
        leaderRenewTimer = 0;
        if (leaderWatchdogTimer && typeof window.clearTimeout === "function") {
            window.clearTimeout(leaderWatchdogTimer);
        }
        leaderWatchdogTimer = 0;
    }

    /** @returns {void} */
    function closeSseStream() {
        clearSseReconnectTimer();
        if (sseSource) {
            try {
                sseSource.close();
            } catch {
                // Ignore close errors.
            }
            sseSource = null;
        }
        sseConnected = false;
    }

    /** @returns {number} */
    function nextSyncDelay() {
        let delay = syncActive ? 1500 : 6000;
        for (const watcher of syncWatchers) {
            const candidate = syncActive ? watcher.busyIntervalMs : watcher.idleIntervalMs;
            if (Number.isFinite(candidate) && candidate > 0 && candidate < delay) {
                delay = candidate;
            }
        }
        return delay;
    }

    /** @returns {void} */
    function scheduleSyncCheck() {
        clearSyncTimer();
        if (!isConnected() || syncAccessRevoked || syncWatchers.size === 0 || isPageHidden() || syncInFlight) {
            return;
        }
        if (isPushHealthy()) {
            return;
        }
        if (typeof window.setTimeout !== "function") {
            return;
        }
        syncTimer = window.setTimeout(() => {
            syncTimer = 0;
            void runSyncCheck();
        }, nextSyncDelay());
    }

    /** @returns {void} */
    function stopSyncCoordinator(preservePending = false) {
        clearSyncTimer();
        closeSseStream();
        clearLeaderTimers();
        if (isSyncLeader) {
            clearOwnLeaderLease();
            postSyncMessage({ type: "leader-bye", tabId: syncTabId });
        }
        isSyncLeader = false;
        leaderSseConnected = false;
        leaderLastSeenAt = 0;
        if (syncChannel) {
            try {
                syncChannel.close();
            } catch {
                // Ignore channel close errors.
            }
            syncChannel = null;
        }
        syncSnapshot = null;
        syncLatestKnownSnapshot = null;
        for (const watcher of syncWatchers) {
            if (watcher.debounceTimer && typeof window.clearTimeout === "function") {
                window.clearTimeout(watcher.debounceTimer);
            }
            watcher.debounceTimer = 0;
            if (!preservePending) watcher.pendingDomains.clear();
        }
    }

    /**
     * @param {{ active?: boolean, versions?: Record<string, number> }} snapshot
     * @returns {void}
     */
    function handleIncomingPushSnapshot(snapshot) {
        if (!snapshot || typeof snapshot !== "object" || !snapshot.versions || typeof snapshot.versions !== "object") {
            return;
        }
        syncLatestKnownSnapshot = snapshot;
        syncActive = Boolean(snapshot.active);
        if (isPageHidden()) {
            if (!syncSnapshot) {
                syncSnapshot = snapshot;
            }
            return;
        }
        void applySyncSnapshot(snapshot);
    }

    /** @returns {void} */
    function scheduleSseReconnect() {
        clearSseReconnectTimer();
        if (sseDisabled || syncAccessRevoked || !isConnected() || !isSyncLeader || syncWatchers.size === 0) {
            return;
        }
        if (typeof window.setTimeout !== "function") {
            return;
        }
        const index = Math.min(sseReconnectAttempt, SSE_BACKOFF_MS.length - 1);
        const delay = SSE_BACKOFF_MS[index];
        sseReconnectAttempt += 1;
        sseReconnectTimer = window.setTimeout(() => {
            sseReconnectTimer = 0;
            openSseStream();
        }, delay);
    }

    /** @returns {void} */
    function openSseStream() {
        if (sseDisabled || syncAccessRevoked || !isConnected() || !isSyncLeader || syncWatchers.size === 0) {
            return;
        }
        const EventSourceCtor = getEventSourceCtor();
        if (!EventSourceCtor) {
            return;
        }
        if (sseSource) {
            return;
        }
        clearSseReconnectTimer();
        let source;
        try {
            source = new EventSourceCtor("/v1/sync-events" + (syncScope ? "?page=" + syncScope : ""));
        } catch {
            scheduleSseReconnect();
            scheduleSyncCheck();
            return;
        }
        sseSource = source;
        const onSync = (event) => {
            if (sseSource !== source) {
                return;
            }
            let snapshot = null;
            try {
                snapshot = JSON.parse(String(event?.data || ""));
            } catch {
                return;
            }
            if (!snapshot || typeof snapshot !== "object" || !snapshot.versions || typeof snapshot.versions !== "object") {
                return;
            }
            sseConnected = true;
            sseReconnectAttempt = 0;
            clearSyncTimer();
            clearSseReconnectTimer();
            postSyncMessage({
                type: "sync-snapshot",
                tabId: syncTabId,
                snapshot
            });
            handleIncomingPushSnapshot(snapshot);
        };
        const onAuthExpired = () => {
            if (sseSource !== source) {
                return;
            }
            sseDisabled = true;
            closeSseStream();
            postSyncMessage({ type: "auth-expired", tabId: syncTabId });
            void refreshAuthFromStatus();
        };
        const onError = () => {
            if (sseSource !== source) {
                return;
            }
            closeSseStream();
            postSyncMessage({
                type: "leader-heartbeat",
                tabId: syncTabId,
                connected: false,
                snapshot: syncLatestKnownSnapshot || syncSnapshot
            });
            if (!isPageHidden()) {
                void runSyncCheck().then(() => {
                    scheduleSseReconnect();
                });
            } else {
                scheduleSseReconnect();
            }
        };
        if (typeof source.addEventListener === "function") {
            source.addEventListener("sync", onSync);
            source.addEventListener("auth-expired", onAuthExpired);
        }
        source.onerror = onError;
    }

    /** @returns {void} */
    function scheduleLeaderRenew() {
        clearLeaderTimers();
        if (!isSyncLeader || !isConnected() || syncAccessRevoked || syncWatchers.size === 0) {
            return;
        }
        if (typeof window.setTimeout !== "function") {
            return;
        }
        leaderRenewTimer = window.setTimeout(() => {
            leaderRenewTimer = 0;
            if (!isSyncLeader || !isConnected() || syncAccessRevoked || syncWatchers.size === 0) {
                return;
            }
            if (syncChannel) {
                const kept = writeSyncLeaderLease(Date.now() + SYNC_LEASE_TTL_MS);
                if (!kept) {
                    becomeSyncFollower();
                    return;
                }
                postSyncMessage({
                    type: "leader-heartbeat",
                    tabId: syncTabId,
                    connected: sseConnected,
                    snapshot: syncLatestKnownSnapshot || syncSnapshot
                });
            }
            scheduleLeaderRenew();
        }, SYNC_LEASE_RENEW_MS);
    }

    /** @returns {void} */
    function scheduleFollowerWatchdog() {
        clearLeaderTimers();
        if (isSyncLeader || !syncChannel || !isConnected() || syncAccessRevoked || syncWatchers.size === 0) {
            return;
        }
        if (typeof window.setTimeout !== "function") {
            return;
        }
        leaderWatchdogTimer = window.setTimeout(() => {
            leaderWatchdogTimer = 0;
            if (isSyncLeader || !isConnected() || syncAccessRevoked || syncWatchers.size === 0) {
                return;
            }
            const lease = readSyncLeaderLease();
            const now = Date.now();
            if (!lease || lease.expiresAt <= now || (leaderLastSeenAt > 0 && (now - leaderLastSeenAt) >= SYNC_LEASE_TTL_MS)) {
                leaderSseConnected = false;
                electSyncLeader();
                return;
            }
            if (!isPushHealthy()) {
                scheduleSyncCheck();
            }
            scheduleFollowerWatchdog();
        }, SYNC_WATCHDOG_MS);
    }

    /** @returns {void} */
    function becomeSyncLeader() {
        isSyncLeader = true;
        leaderSseConnected = false;
        leaderLastSeenAt = Date.now();
        if (syncChannel) {
            postSyncMessage({
                type: "leader-hello",
                tabId: syncTabId,
                connected: sseConnected,
                snapshot: syncLatestKnownSnapshot || syncSnapshot
            });
            scheduleLeaderRenew();
        }
        openSseStream();
    }

    /** @returns {void} */
    function becomeSyncFollower() {
        if (isSyncLeader) {
            clearOwnLeaderLease();
        }
        isSyncLeader = false;
        closeSseStream();
        clearLeaderTimers();
        if (syncChannel) {
            postSyncMessage({ type: "follower-hello", tabId: syncTabId });
            scheduleFollowerWatchdog();
        }
        scheduleSyncCheck();
    }

    /** @returns {void} */
    function ensureSyncChannel() {
        if (syncChannel) {
            return;
        }
        const BroadcastChannelCtor = getBroadcastChannelCtor();
        if (!BroadcastChannelCtor) {
            return;
        }
        try {
            syncChannel = new BroadcastChannelCtor(SYNC_CHANNEL_NAME + syncScope);
        } catch {
            syncChannel = null;
            return;
        }
        syncChannel.onmessage = (event) => {
            const msg = event?.data;
            if (!msg || typeof msg !== "object" || msg.tabId === syncTabId) {
                return;
            }
            if (!isConnected() || syncAccessRevoked || syncWatchers.size === 0) {
                return;
            }
            if (msg.type === "leader-hello" || msg.type === "leader-heartbeat") {
                if (isSyncLeader && msg.type === "leader-hello") {
                    if (String(msg.tabId) < syncTabId) {
                        becomeSyncFollower();
                    } else {
                        writeSyncLeaderLease(Date.now() + SYNC_LEASE_TTL_MS);
                        postSyncMessage({
                            type: "leader-hello",
                            tabId: syncTabId,
                            connected: sseConnected,
                            snapshot: syncLatestKnownSnapshot || syncSnapshot
                        });
                        return;
                    }
                }
                if (!isSyncLeader) {
                    leaderLastSeenAt = Date.now();
                    leaderSseConnected = msg.connected === true;
                    if (msg.snapshot) {
                        handleIncomingPushSnapshot(msg.snapshot);
                    }
                    if (leaderSseConnected) {
                        clearSyncTimer();
                    } else {
                        scheduleSyncCheck();
                    }
                }
                return;
            }
            if (msg.type === "follower-hello") {
                if (isSyncLeader) {
                    postSyncMessage({
                        type: "leader-heartbeat",
                        tabId: syncTabId,
                        connected: sseConnected,
                        snapshot: syncLatestKnownSnapshot || syncSnapshot
                    });
                }
                return;
            }
            if (msg.type === "sync-snapshot") {
                if (!isSyncLeader) {
                    leaderLastSeenAt = Date.now();
                    leaderSseConnected = true;
                    clearSyncTimer();
                    handleIncomingPushSnapshot(msg.snapshot);
                }
                return;
            }
            if (msg.type === "auth-expired") {
                sseDisabled = true;
                closeSseStream();
                void refreshAuthFromStatus();
                return;
            }
            if (msg.type === "leader-bye") {
                if (!isSyncLeader) {
                    leaderSseConnected = false;
                    leaderLastSeenAt = 0;
                    electSyncLeader();
                }
            }
        };
    }

    /** @returns {void} */
    function bindSyncUnload() {
        if (syncUnloadBound || typeof window === "undefined" || typeof window.addEventListener !== "function") {
            return;
        }
        syncUnloadBound = true;
        const releaseOnExit = () => {
            const wasLeader = isSyncLeader;
            isSyncLeader = false;
            closeSseStream();
            clearLeaderTimers();
            clearSyncTimer();
            if (wasLeader) {
                clearOwnLeaderLease();
                postSyncMessage({ type: "leader-bye", tabId: syncTabId });
            }
            if (syncChannel) {
                try {
                    syncChannel.close();
                } catch {
                    // Ignore channel close errors.
                }
                syncChannel = null;
            }
        };
        window.addEventListener("beforeunload", releaseOnExit);
        window.addEventListener("pagehide", releaseOnExit);
    }

    /** @returns {void} */
    function electSyncLeader() {
        if (sseDisabled || syncAccessRevoked || !isConnected() || syncWatchers.size === 0) {
            return;
        }
        if (!getEventSourceCtor()) {
            scheduleSyncCheck();
            return;
        }
        bindSyncUnload();
        ensureSyncChannel();
        if (!syncChannel) {
            becomeSyncLeader();
            return;
        }
        const now = Date.now();
        const lease = readSyncLeaderLease();
        if (!lease || lease.expiresAt <= now || lease.tabId === syncTabId) {
            if (writeSyncLeaderLease(now + SYNC_LEASE_TTL_MS)) {
                becomeSyncLeader();
                return;
            }
        }
        becomeSyncFollower();
    }

    /** @returns {Promise<void>} */
    async function refreshAuthFromStatus() {
        try {
            const status = await request("/v1/status");
            const nextAuth = status?.auth?.enabled === true
                ? { enabled: true, user: status.auth.user || null }
                : { enabled: false, user: null };
            const changed = JSON.stringify(nextAuth) !== JSON.stringify(authState);
            authState = nextAuth;
            if (changed) {
                previews.clear();
                iconCache.clear();
                writeShellSnapshot({ auth: authState, connected: true });
                mountNavigation();
                mountAuthControls();
            }
            const currentPage = String(document.body?.dataset?.page || "");
            if (authState.enabled && currentPage && !canViewPage(currentPage)) {
                syncAccessRevoked = true;
                stopSyncCoordinator();
                showAccessDenied();
                return;
            }
            if (changed && typeof document.dispatchEvent === "function" && typeof Event === "function") {
                document.dispatchEvent(new Event("stowling:auth-updated"));
            }
        } catch {
            // 401 redirect is handled inside request(); ignore transient failures here.
        }
    }

    /**
     * @param {object} watcher
     * @param {Set<string> | null} changedDomains
     * @param {object | null} snapshot
     * @returns {Promise<void>}
     */
    async function invokeWatcher(watcher, changedDomains, snapshot) {
        if (!syncWatchers.has(watcher) || !isConnected() || isPageHidden()) {
            return;
        }
        if (watcher.running) {
            if (changedDomains) {
                for (const domain of changedDomains) {
                    watcher.pendingDomains.add(domain);
                }
            }
            watcher.rerunAfterFinish = true;
            return;
        }
        watcher.running = true;
        try {
            await Promise.resolve().then(() => watcher.onChange(changedDomains, snapshot));
        } finally {
            watcher.running = false;
            if (watcher.rerunAfterFinish && syncWatchers.has(watcher) && isConnected() && !isPageHidden()) {
                watcher.rerunAfterFinish = false;
                const nextDomains = watcher.pendingDomains.size > 0
                    ? new Set(watcher.pendingDomains)
                    : null;
                watcher.pendingDomains.clear();
                if (nextDomains) {
                    void invokeWatcher(watcher, nextDomains, syncSnapshot);
                }
            } else {
                watcher.rerunAfterFinish = false;
            }
        }
    }

    /**
     * @param {object} watcher
     * @param {object | null} snapshot
     * @returns {Promise<void>}
     */
    async function flushWatcher(watcher, snapshot) {
        if (watcher.debounceTimer && typeof window.clearTimeout === "function") {
            window.clearTimeout(watcher.debounceTimer);
        }
        watcher.debounceTimer = 0;
        if (watcher.pendingDomains.size === 0) {
            return;
        }
        const domains = new Set(watcher.pendingDomains);
        watcher.pendingDomains.clear();
        await invokeWatcher(watcher, domains, snapshot || syncSnapshot);
    }

    /**
     * @param {{ active?: boolean, versions?: Record<string, number> }} snapshot
     * @returns {Promise<void>}
     */
    async function applySyncSnapshot(snapshot) {
        if (!snapshot || typeof snapshot !== "object" || !snapshot.versions || typeof snapshot.versions !== "object") {
            return;
        }
        syncActive = Boolean(snapshot.active);
        const previous = syncSnapshot?.versions || null;
        syncSnapshot = snapshot;
        if (!previous) {
            return;
        }
        const next = snapshot.versions;
        const changed = new Set();
        for (const key of Object.keys(next)) {
            if (!Object.prototype.hasOwnProperty.call(previous, key) || previous[key] !== next[key]) {
                changed.add(key);
            }
        }
        if (changed.has("auth")) {
            await refreshAuthFromStatus();
            if (!isConnected() || syncAccessRevoked) {
                return;
            }
        }
        if (changed.size === 0) {
            return;
        }
        const immediateTasks = [];
        for (const watcher of Array.from(syncWatchers)) {
            const matched = new Set();
            for (const domain of watcher.domains) {
                if (changed.has(domain)) {
                    matched.add(domain);
                }
            }
            if (matched.size === 0) {
                continue;
            }
            if (watcher.debounceMs > 0 && typeof window.setTimeout === "function") {
                for (const domain of matched) {
                    watcher.pendingDomains.add(domain);
                }
                if (!watcher.debounceTimer) {
                    watcher.debounceTimer = window.setTimeout(() => {
                        void flushWatcher(watcher, syncSnapshot);
                    }, watcher.debounceMs);
                }
            } else {
                immediateTasks.push(invokeWatcher(watcher, matched, snapshot));
            }
        }
        if (immediateTasks.length > 0) {
            await Promise.allSettled(immediateTasks);
        }
    }

    /**
     * @param {{ primeOnly?: boolean }} [options]
     * @returns {Promise<void>}
     */
    async function runSyncCheck(options = {}) {
        const scope = lifetime;
        const primeOnly = options.primeOnly === true;
        if (syncInFlight || !isConnected() || syncAccessRevoked || syncWatchers.size === 0) {
            return;
        }
        if (!primeOnly && isPageHidden()) {
            return;
        }
        clearSyncTimer();
        syncInFlight = true;
        try {
            if (!syncVersionsSupported) {
                if (!primeOnly) {
                    await Promise.allSettled(
                        Array.from(syncWatchers, (watcher) => invokeWatcher(watcher, null, null))
                    );
                }
                return;
            }
            const snapshot = await request("/v1/sync-versions");
            if (scope.signal.aborted) return;
            if (!snapshot || typeof snapshot !== "object" || !snapshot.versions || typeof snapshot.versions !== "object") {
                return;
            }
            if (primeOnly && !syncSnapshot) {
                syncActive = Boolean(snapshot.active);
                syncSnapshot = snapshot;
                return;
            }
            await applySyncSnapshot(snapshot);
        } catch (error) {
            if (scope.signal.aborted) return;
            if (error instanceof ApiError && (error.status === 404 || error.code === "not_found")) {
                syncVersionsSupported = false;
                sseDisabled = true;
                closeSseStream();
                return;
            }
            if (!primeOnly) {
                for (const watcher of Array.from(syncWatchers)) {
                    if (typeof watcher.onError === "function") {
                        try {
                            watcher.onError(error);
                        } catch {
                            // Isolate watcher error handlers.
                        }
                    }
                }
            }
        } finally {
            if (scope === lifetime) {
                syncInFlight = false;
                if (!primeOnly) scheduleSyncCheck();
            }
        }
    }

    /** @returns {void} */
    function bindSyncVisibility() {
        if (syncVisibilityBound || typeof document === "undefined" || typeof document.addEventListener !== "function") {
            return;
        }
        syncVisibilityBound = true;
        document.addEventListener("visibilitychange", () => {
            if (isPageHidden()) {
                if (syncScope) {
                    pausedSnapshot = syncSnapshot;
                    // A received change may still be waiting for the warehouse debounce.
                    stopSyncCoordinator(true);
                    return;
                }
                clearSyncTimer();
                for (const watcher of syncWatchers) {
                    if (watcher.debounceTimer && typeof window.clearTimeout === "function") {
                        window.clearTimeout(watcher.debounceTimer);
                        watcher.debounceTimer = 0;
                    }
                }
                return;
            }
            if (!isConnected() || syncAccessRevoked || syncWatchers.size === 0) {
                return;
            }
            if (syncScope) {
                syncSnapshot = pausedSnapshot;
                pausedSnapshot = null;
                for (const watcher of syncWatchers) {
                    if (watcher.pendingDomains.size) void flushWatcher(watcher, syncSnapshot);
                    else if (!syncSnapshot) void invokeWatcher(watcher, null, null);
                }
                startSyncCoordinator();
                if (!getEventSourceCtor() || sseDisabled) void runSyncCheck();
                return;
            }
            for (const watcher of Array.from(syncWatchers)) {
                if (watcher.pendingDomains.size > 0) {
                    void flushWatcher(watcher, syncLatestKnownSnapshot || syncSnapshot);
                }
            }
            if (isPushHealthy()) {
                if (syncLatestKnownSnapshot) {
                    void applySyncSnapshot(syncLatestKnownSnapshot);
                }
                return;
            }
            void runSyncCheck();
            if (!sseDisabled && getEventSourceCtor()) {
                if (isSyncLeader) {
                    if (!sseSource) {
                        sseReconnectAttempt = 0;
                        openSseStream();
                    }
                } else {
                    electSyncLeader();
                }
            }
        });
    }

    /** @returns {void} */
    function startSyncCoordinator() {
        bindSyncVisibility();
        if (syncScope && isPageHidden()) return;
        if (!isConnected() || syncAccessRevoked || syncWatchers.size === 0) {
            return;
        }
        if (getEventSourceCtor() && !sseDisabled) {
            electSyncLeader();
            return;
        }
        scheduleSyncCheck();
    }

    /**
     * @param {{
     *   domains: string[],
     *   busyIntervalMs?: number,
     *   idleIntervalMs?: number,
     *   debounceMs?: number,
     *   onChange: (changedDomains: Set<string> | null, snapshot: object | null) => void | Promise<void>,
     *   onError?: (error: unknown) => void
     * }} options
     * @returns {{ stop: () => void, checkNow: () => Promise<void>, cancelPending: () => void, setActiveHint: (active: boolean) => void }}
     */
    function watchSync(options) {
        const watcher = {
            domains: Array.isArray(options?.domains) ? options.domains.map(String) : [],
            busyIntervalMs: Number.isFinite(options?.busyIntervalMs) ? options.busyIntervalMs : 1500,
            idleIntervalMs: Number.isFinite(options?.idleIntervalMs) ? options.idleIntervalMs : 6000,
            debounceMs: Number.isFinite(options?.debounceMs) && options.debounceMs > 0 ? options.debounceMs : 0,
            onChange: typeof options?.onChange === "function" ? options.onChange : () => {},
            onError: typeof options?.onError === "function" ? options.onError : null,
            debounceTimer: 0,
            pendingDomains: new Set(),
            running: false,
            rerunAfterFinish: false
        };
        syncWatchers.add(watcher);
        if (isConnected() && !syncAccessRevoked) {
            if (getEventSourceCtor() && !sseDisabled) {
                startSyncCoordinator();
            } else if (!syncSnapshot && !syncInFlight) {
                void runSyncCheck({ primeOnly: true }).then(() => startSyncCoordinator());
            } else {
                startSyncCoordinator();
            }
        }
        return {
            stop() {
                if (watcher.debounceTimer && typeof window.clearTimeout === "function") {
                    window.clearTimeout(watcher.debounceTimer);
                    watcher.debounceTimer = 0;
                }
                watcher.pendingDomains.clear();
                syncWatchers.delete(watcher);
                if (syncWatchers.size === 0) {
                    stopSyncCoordinator();
                } else {
                    scheduleSyncCheck();
                }
            },
            checkNow() {
                return runSyncCheck();
            },
            cancelPending() {
                if (watcher.debounceTimer && typeof window.clearTimeout === "function") {
                    window.clearTimeout(watcher.debounceTimer);
                    watcher.debounceTimer = 0;
                }
                watcher.pendingDomains.clear();
            },
            setActiveHint(active) {
                const next = Boolean(active);
                if (syncActive !== next) {
                    syncActive = next;
                    if (!syncInFlight) {
                        scheduleSyncCheck();
                    }
                }
            }
        };
    }

    /** @returns {void} */
    function mountTheme() {
        const connection = document.querySelector(".connection-state");
        if (!connection || document.querySelector("#theme-toggle, .theme-picker")) {
            return;
        }
        const controls = element("div", "header-controls");
        const button = element("button", "secondary compact theme-toggle");
        button.id = "theme-toggle";
        button.type = "button";
        connection.before(controls);
        controls.append(button, connection);

        /** @param {string | null} value @returns {void} */
        function applyTheme(value) {
            const theme = value === "gray" ? "gray" : "green";
            const green = theme === "green";
            document.documentElement.dataset.theme = theme;
            button.textContent = green ? "主题：浅绿" : "主题：深灰";
            button.setAttribute("aria-pressed", String(green));
            button.setAttribute("aria-label", "浅绿色主题");
            button.title = green ? "切换为深灰主题" : "切换为浅绿主题";
        }

        applyTheme(document.documentElement.dataset.theme);

        /** @returns {void} */
        function toggleTheme() {
            const theme = document.documentElement.dataset.theme === "green" ? "gray" : "green";
            applyTheme(theme);
            try {
                window.localStorage.setItem(THEME_KEY, theme);
            } catch {
                // Keep switching available when the browser blocks local storage.
            }
        }

        /** @param {StorageEvent} event @returns {void} */
        function syncTheme(event) {
            if (event.key === THEME_KEY || event.key === null) {
                applyTheme(event.newValue);
            }
        }

        button.addEventListener("click", toggleTheme);
        window.addEventListener("storage", syncTheme);
    }

    /**
     * @returns {void}
     */
    function mountSkipLink() {
        const main = document.querySelector("main");
        if (!main) {
            return;
        }
        if (!main.id) {
            main.id = "main-content";
        }
        main.tabIndex = -1;
        if (document.querySelector(".skip-link")) return;
        const link = element("a", "skip-link", "跳到主要内容");
        link.href = "#main-content";
        document.body.prepend(link);
    }

    /** @returns {void} */
    function mountSidebar() {
        const sidebar = document.querySelector("#app-sidebar");
        const drawer = document.querySelector("#app-drawer");
        const opener = document.querySelector("#drawer-open");
        const closer = document.querySelector("#drawer-close");
        const toggle = document.querySelector("#sidebar-toggle");
        if (!sidebar) {
            return;
        }

        /** @param {boolean} compact @param {boolean} [persist] @returns {void} */
        function applyCompact(compact, persist = true) {
            if (compact) {
                document.documentElement.dataset.sidebar = "compact";
            } else {
                delete document.documentElement.dataset.sidebar;
            }
            if (toggle) {
                const label = compact ? "展开侧栏" : "收起侧栏";
                toggle.title = label;
                toggle.setAttribute("aria-label", label);
                toggle.setAttribute("aria-expanded", String(!compact));
                const textNode = toggle.querySelector(".nav-label");
                if (textNode) {
                    textNode.textContent = label;
                }
            }
            if (!persist) {
                return;
            }
            try {
                window.localStorage.setItem(SIDEBAR_KEY, compact ? "compact" : "expanded");
            } catch {
                // Keep toggling available when browser storage is blocked.
            }
        }

        applyCompact(document.documentElement.dataset.sidebar === "compact", false);

        toggle?.addEventListener("click", () => {
            applyCompact(document.documentElement.dataset.sidebar !== "compact");
        });

        window.addEventListener("storage", (event) => {
            if (event.key === SIDEBAR_KEY || event.key === null) {
                applyCompact(event.newValue === "compact", false);
            }
        });

        if (!drawer || !opener || typeof window.matchMedia !== "function") {
            return;
        }
        const mobile = window.matchMedia("(max-width: 767px)");
        const placeSidebar = () => {
            if (mobile.matches) {
                drawer.append(sidebar);
            } else {
                if (drawer.open) {
                    drawer.close();
                }
                drawer.before(sidebar);
            }
        };
        placeSidebar();
        mobile.addEventListener("change", placeSidebar);

        opener.addEventListener("click", () => {
            drawer.showModal();
            opener.setAttribute("aria-expanded", "true");
            const active = sidebar.querySelector('[aria-current="page"]')
                || sidebar.querySelector(".workspace-nav-link");
            active?.focus();
        });
        closer?.addEventListener("click", () => drawer.close());
        drawer.addEventListener("close", () => {
            opener.setAttribute("aria-expanded", "false");
        });
        drawer.addEventListener("click", (event) => {
            if (event.target === drawer && event.clientX >= drawer.getBoundingClientRect().right) {
                drawer.close();
            }
        });
        sidebar.addEventListener("click", (event) => {
            if (drawer.open && event.target?.closest?.("a")) {
                drawer.close();
            }
        });
    }

    /**
     * @param {string} page
     * @returns {void}
     */
    function mountPage(page) {
        const snapshot = readShellSnapshot();
        if (snapshot?.auth && typeof snapshot.auth.enabled === "boolean") {
            authState = {
                enabled: snapshot.auth.enabled,
                user: snapshot.auth.user || null
            };
        }
        optimisticConnected = snapshot?.connected === true;
        if (document.documentElement?.dataset?.pageEntering === "true") {
            enterFallbackTimer = window.setTimeout(finishPageEnter, 320);
        }
        mountSkipLink();
        document.body.dataset.page = page;
        syncScope = webVersion && ["dashboard", "tasks", "storage", "backpack"].includes(page) ? page : "";
        if (!shellReady) {
            mountSidebar();
            mountTheme();
            bindPageNavigation();
            window.addEventListener("hashchange", mountNavigation);
            shellReady = true;
        }
        mountNavigation();
        if (authState.enabled && authState.user) {
            mountAuthControls();
        }
        if (optimisticConnected) {
            setConnectionState("已连接", true);
        }
        void connectConsole();
    }

    /**
     * @param {object} value
     * @returns {object}
     */
    function clone(value) {
        return JSON.parse(JSON.stringify(value));
    }

    /**
     * @param {string} message
     * @returns {HTMLElement}
     */
    function emptyState(message) {
        return element("div", "empty-state", message);
    }

    /**
     * @param {string} value
     * @returns {string}
     */
    function formatDate(value) {
        if (!value) {
            return "未知";
        }
        const date = new Date(value);
        if (Number.isNaN(date.getTime())) {
            return String(value);
        }
        return new Intl.DateTimeFormat("zh-CN", {
            month: "2-digit",
            day: "2-digit",
            hour: "2-digit",
            minute: "2-digit",
            second: "2-digit"
        }).format(date);
    }

    /**
     * @param {Map<string, string>} labels
     * @param {unknown} value
     * @param {string} fallback
     * @returns {string}
     */
    function translatedLabel(labels, value, fallback = "未知") {
        const raw = String(value ?? "").trim();
        if (!raw) {
            return fallback;
        }
        return labels.get(raw) || labels.get(raw.toUpperCase()) || raw;
    }

    /**
     * @param {unknown} value
     * @returns {string}
     */
    function revisionLabel(value) {
        const raw = String(value ?? "");
        return `配置版本：${raw.slice(0, 12) || "--"}`;
    }

    /** @param {string} value */
    function isSetblockCommand(value) {
        return /^\s*\/setblock\b/i.test(value);
    }

    /**
     * @param {string} value
     * @returns {number[] | null}
     */
    function parseCoordinateTriple(value) {
        if (isSetblockCommand(value)) {
            // F3+I 的方块状态和容器数据也有数字，只读命令开头的三个坐标。
            const match = value.match(
                /^\s*\/setblock[ \t]+([+-]?\d+)[ \t]+([+-]?\d+)[ \t]+([+-]?\d+)(?=\s|$)/i
            );
            if (!match) return null;
            const values = match.slice(1).map(Number);
            return values.every(n => n >= -2147483648 && n <= 2147483647) ? values : null;
        }
        const matches = String(value ?? "").match(
            /[+-]?(?:\d+(?:\.\d+)?|\.\d+)/g
        ) || [];
        if (matches.length !== 3) {
            return null;
        }
        const values = matches.map(Number);
        return values.every(Number.isInteger) ? values : null;
    }

    /**
     * @param {...HTMLInputElement} inputs
     * @returns {void}
     */
    function bindCoordinateInputs(...inputs) {
        if (inputs.length !== 3 || inputs.some((input) => !input)) {
            return;
        }
        if (inputs.some((input) => input.dataset.coordinateTriple === "true")) {
            return;
        }
        let lastHandledAt = 0;
        const applyRawText = (event, raw) => {
            const text = String(raw || "");
            const values = parseCoordinateTriple(text);
            if (!values) {
                if (isSetblockCommand(text)) event.preventDefault();
                return false;
            }
            event.preventDefault();
            lastHandledAt = Date.now();
            inputs.forEach((control, index) => {
                control.value = String(values[index]);
            });
            inputs.forEach((control) => {
                control.dispatchEvent(new Event("input", { bubbles: true }));
                control.dispatchEvent(new Event("change", { bubbles: true }));
            });
            try {
                inputs[0].focus();
                inputs[0].select?.();
            } catch {
                // Ignore browser selection restrictions on numeric inputs.
            }
            return true;
        };
        for (const input of inputs) {
            input.dataset.coordinateTriple = "true";
            input.addEventListener("paste", (event) => {
                applyRawText(event, event.clipboardData?.getData("text") || "");
            });
            input.addEventListener("beforeinput", (event) => {
                if (Date.now() - lastHandledAt < 50) return;
                const raw = event.data ?? event.dataTransfer?.getData?.("text") ?? "";
                if (!raw || /^[+-]?\d+$/.test(raw.trim())) return;
                if (isSetblockCommand(raw) || parseCoordinateTriple(raw)) {
                    applyRawText(event, raw);
                }
            });
        }
    }

    if (webVersion && NAV_ITEMS.some(item => item.page === document.body.dataset.page)) {
        templates.set(document.body.dataset.page, template(document));
        preconnect();
    }

    window.Stowling = Object.freeze({
        get pageEvents() { return {signal: lifetime.signal}; },
        guard: guard => guards.add(guard),
        onLeave: callback => lifetime.signal.addEventListener("abort", callback, {once: true}),
        previews,
        ApiError,
        authEnabled,
        bindCoordinateInputs,
        canEditPage,
        canEditTask,
        canManageRuntime,
        canRunTask,
        canViewPage,
        canViewTask,
        clone,
        currentUser,
        element,
        emptyState,
        firstAllowedHref,
        formatDate,
        handleError,
        hasAnyTaskPermission,
        isAdmin,
        isConnected,
        isSetblockCommand,
        itemIcon,
        mountPage,
        onConnected,
        pagePermission,
        parseCoordinateTriple,
        request,
        revisionLabel,
        showToast,
        taskPermission,
        translatedLabel,
        watchSync
    });
})();
