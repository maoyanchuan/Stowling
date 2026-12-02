(() => {
    "use strict";

    const THEME_KEY = "stowling.theme";
    const NAV_ITEMS = Object.freeze([
        { page: "dashboard", href: "/index.html", label: "状态概览" },
        { page: "coordinates", href: "/coordinates.html", label: "坐标" },
        { page: "tasks", href: "/tasks.html", label: "任务管理" },
        { page: "backpack", href: "/backpack.html", label: "背包管理" },
        { page: "storage", href: "/storage.html", label: "库存管理" }
    ]);
    const connectedHandlers = new Set();
    const itemIcons = new Map();

    let connected = false;
    let connectBusy = false;
    let connectionFailed = false;
    let configurationUnavailable = false;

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
    async function request(path, options = {}) {
        const controller = new AbortController();
        const timeout = window.setTimeout(() => controller.abort(), 12000);
        const headers = new Headers(options.headers || {});
        headers.set("Accept", "application/json");
        try {
            const response = await fetch(path, {
                ...options,
                headers,
                signal: controller.signal,
                cache: "no-store"
            });
            const text = await response.text();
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
                throw new ApiError(
                    friendlyMessage(code, fallback),
                    response.status,
                    code,
                    payload?.error || null
                );
            }
            return payload;
        } catch (error) {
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
        if (!itemIcons.has(model)) {
            itemIcons.set(model, request(`/v1/player-inventory/icons/${model}`).then(source => {
                return typeof source === "string" && source.startsWith("data:image/png;base64,")
                    ? source : "";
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
            [403, "当前请求没有访问权限"],
            [404, "请求的资源不存在"],
            [405, "服务器不接受此操作"],
            [409, "配置或任务状态已发生变化"],
            [413, "请求内容过大"]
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
            ["not_found", "请求的资源不存在"]
        ]);
        return messages.get(code) || fallback;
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
        const message = error instanceof Error ? error.message : "未知错误";
        showToast(`${context}：${message}`, true);
    }

    /**
     * @param {string} text
     * @returns {void}
     */
    function setConnectionState(text) {
        const label = document.querySelector("#connection-label");
        const dot = document.querySelector("#connection-dot");
        if (label) {
            label.textContent = text;
        }
        dot?.classList.toggle("online", connected);
        dot?.classList.toggle("offline", !connected);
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
     * @param {object} item
     * @param {string} activePage
     * @returns {HTMLElement}
     */
    function navigationLink(item, activePage) {
        const link = document.createElement("a");
        link.className = "workspace-nav-link";
        link.href = item.href;
        link.dataset.page = item.page;
        link.textContent = item.label;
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
        const existing = Array.from(nav.children || []);
        const matches = existing.length === NAV_ITEMS.length
            && existing.every((node, index) => node.tagName === "A"
                && node.dataset?.page === NAV_ITEMS[index].page);
        if (matches) {
            existing.forEach((link, index) => {
                const active = navigationItemActive(NAV_ITEMS[index], activePage);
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
        for (const item of NAV_ITEMS) {
            nav.append(navigationLink(item, activePage));
        }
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
            workspace.querySelector("#app-nav")?.after(panel);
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
        workspace.querySelector("#app-nav")?.after(panel);
    }

    /**
     * @returns {Promise<void>}
     */
    async function connectConsole() {
        if (connectBusy) {
            return;
        }
        connectBusy = true;
        setConnectionState("正在连接…");
        if (connectionFailed) {
            showConnectionLoading("正在连接 Stowling…");
        }
        try {
            const status = await request("/v1/status");
            connected = true;
            connectionFailed = false;
            renderConfigurationStatus(status);
            setConnectionState("已连接");
            document.querySelector("#workspace")?.setAttribute("aria-hidden", "false");
            document.querySelector("#connection-shell")?.classList.add("connected");
            if (!configurationUnavailable) {
                for (const handler of connectedHandlers) {
                    await handler();
                }
            }
        } catch (error) {
            connected = false;
            connectionFailed = true;
            setConnectionState("未连接");
            document.querySelector("#workspace")?.setAttribute("aria-hidden", "true");
            renderConfigurationStatus(null);
            const message = error instanceof Error
                ? error.message
                : "无法连接 Stowling，请确认服务正在运行";
            showConnectionFailure(message);
            handleError(error, "连接失败");
        } finally {
            connectBusy = false;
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
        const link = element("a", "skip-link", "跳到主要内容");
        link.href = "#main-content";
        document.body.prepend(link);
    }

    /**
     * @param {string} page
     * @returns {void}
     */
    function mountPage(page) {
        mountSkipLink();
        document.body.dataset.page = page;
        mountTheme();
        mountNavigation();
        window.addEventListener("hashchange", mountNavigation);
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

    /**
     * @param {string} value
     * @returns {number[] | null}
     */
    function parseCoordinateTriple(value) {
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
        for (const input of inputs) {
            input.dataset.coordinateTriple = "true";
            input.addEventListener("paste", (event) => {
                const values = parseCoordinateTriple(
                    event.clipboardData?.getData("text") || ""
                );
                if (!values) {
                    return;
                }
                event.preventDefault();
                inputs.forEach((control, index) => {
                    control.value = String(values[index]);
                    control.dispatchEvent(new Event("input", { bubbles: true }));
                    control.dispatchEvent(new Event("change", { bubbles: true }));
                });
                inputs[0].focus();
                inputs[0].select();
            });
        }
    }

    window.Stowling = Object.freeze({
        ApiError,
        bindCoordinateInputs,
        clone,
        element,
        emptyState,
        formatDate,
        handleError,
        isConnected,
        itemIcon,
        mountPage,
        onConnected,
        parseCoordinateTriple,
        request,
        revisionLabel,
        showToast,
        translatedLabel
    });
})();
