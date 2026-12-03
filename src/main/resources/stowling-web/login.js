(() => {
    "use strict";

    const THEME_KEY = "stowling.theme";
    const elements = {
        themeToggle: document.querySelector("#theme-toggle"),
        eyebrow: document.querySelector("#auth-eyebrow"),
        title: document.querySelector("#auth-title"),
        description: document.querySelector("#auth-description"),
        form: document.querySelector("#auth-form"),
        username: document.querySelector("#auth-username"),
        usernameHelp: document.querySelector("#auth-username-help"),
        password: document.querySelector("#auth-password"),
        passwordHelp: document.querySelector("#auth-password-help"),
        confirmGroup: document.querySelector("#auth-confirm-group"),
        confirm: document.querySelector("#auth-password-confirm"),
        message: document.querySelector("#auth-message"),
        submit: document.querySelector("#auth-submit"),
        footerNote: document.querySelector("#auth-footer-note")
    };

    let setupMode = false;
    let busy = false;

    /** @param {string | null} value */
    function applyTheme(value) {
        const theme = value === "gray" ? "gray" : "green";
        const green = theme === "green";
        document.documentElement.dataset.theme = theme;
        if (elements.themeToggle) {
            elements.themeToggle.textContent = green ? "主题：浅绿" : "主题：深灰";
            elements.themeToggle.setAttribute("aria-pressed", String(green));
            elements.themeToggle.title = green ? "切换为深灰主题" : "切换为浅绿主题";
        }
    }

    function bindTheme() {
        applyTheme(document.documentElement.dataset.theme);
        elements.themeToggle?.addEventListener("click", () => {
            const next = document.documentElement.dataset.theme === "green" ? "gray" : "green";
            applyTheme(next);
            try {
                window.localStorage.setItem(THEME_KEY, next);
            } catch {
                // Ignore storage blocks.
            }
        });
        window.addEventListener("storage", (event) => {
            if (event.key === THEME_KEY || event.key === null) {
                applyTheme(event.newValue);
            }
        });
    }

    /** @param {string} text @param {boolean} isError */
    function showMessage(text, isError = true) {
        elements.message.textContent = text;
        elements.message.classList.toggle("error", Boolean(text) && isError);
    }

    /** @param {boolean} isSetup */
    function renderMode(isSetup) {
        setupMode = isSetup;
        elements.form.hidden = false;
        elements.footerNote.hidden = false;
        elements.usernameHelp.hidden = !isSetup;
        elements.passwordHelp.hidden = !isSetup;
        elements.confirmGroup.hidden = !isSetup;
        elements.confirm.required = isSetup;
        elements.password.autocomplete = isSetup ? "new-password" : "current-password";
        if (isSetup) {
            document.title = "初始化管理员 · Stowling";
            elements.eyebrow.textContent = "首次启用";
            elements.title.textContent = "创建管理员账号";
            elements.description.textContent =
                "访问控制已开启。请先在本机创建第一个管理员账号，创建后此初始化入口会自动关闭。";
            elements.submit.textContent = "创建管理员并登录";
            if (!elements.username.value) {
                elements.username.value = "admin";
            }
        } else {
            document.title = "登录 · Stowling";
            elements.eyebrow.textContent = "访问控制已启用";
            elements.title.textContent = "登录 Stowling 控制台";
            elements.description.textContent = "请输入管理员分配的用户名和密码继续访问。";
            elements.submit.textContent = "登录";
        }
        elements.username.focus();
    }

    /** @param {string} path @param {RequestInit} options */
    async function requestJson(path, options = {}) {
        const headers = new Headers(options.headers || {});
        headers.set("Accept", "application/json");
        const method = String(options.method || "GET").toUpperCase();
        if (method !== "GET" && method !== "HEAD") {
            headers.set("X-Stowling-Client", "web");
        }
        const response = await fetch(path, {
            ...options,
            headers,
            cache: "no-store"
        });
        const text = await response.text();
        let payload = null;
        if (text) {
            try {
                payload = JSON.parse(text);
            } catch {
                payload = null;
            }
        }
        if (!response.ok) {
            const code = String(payload?.error?.code || "");
            const message = friendlyError(code, payload?.error?.message, response.status);
            const error = new Error(message);
            error.status = response.status;
            error.code = code;
            throw error;
        }
        return payload;
    }

    /** @param {string} code @param {string | undefined} fallback @param {number} status */
    function friendlyError(code, fallback, status) {
        const map = new Map([
            ["invalid_credentials", "用户名或密码错误"],
            ["account_disabled", "该账号已被停用，请联系管理员"],
            ["rate_limited", "登录失败次数过多，请稍后再试"],
            ["setup_completed", "管理员已完成初始化，请直接登录"],
            ["csrf_required", "请求校验未通过，请刷新页面后重试"]
        ]);
        if (map.has(code)) {
            return map.get(code);
        }
        if (fallback) {
            return String(fallback);
        }
        if (status === 429) {
            return "尝试次数过多，请稍后再试";
        }
        return "操作失败，请确认游戏服务正在运行";
    }

    /** @param {object} user */
    function destinationForUser(user) {
        if (!user || user.admin) {
            return "/index.html";
        }
        const pages = user.permissions?.pages || {};
        const tasks = user.permissions?.tasks || {};
        if (pages.dashboard && pages.dashboard !== "none") return "/index.html";
        if (pages.coordinates && pages.coordinates !== "none") return "/coordinates.html";
        if (Object.values(tasks).some((level) => level && level !== "none")) return "/tasks.html";
        if (pages.backpack && pages.backpack !== "none") return "/backpack.html";
        if (pages.storage && pages.storage !== "none") return "/storage.html";
        return "/index.html";
    }

    async function loadSession() {
        try {
            const session = await requestJson("/v1/auth/session");
            if (!session?.enabled) {
                window.location.replace("/index.html");
                return;
            }
            if (session.authenticated) {
                window.location.replace(destinationForUser(session.user));
                return;
            }
            renderMode(session.setupRequired === true);
        } catch (error) {
            elements.title.textContent = "无法连接 Stowling";
            elements.description.textContent =
                error instanceof Error ? error.message : "请确认游戏与控制服务正在运行。";
            elements.form.hidden = true;
            elements.footerNote.hidden = false;
        }
    }

    async function handleSubmit(event) {
        event.preventDefault();
        if (busy) return;
        showMessage("");
        const username = elements.username.value.trim();
        const password = elements.password.value;
        if (!username || !password) {
            showMessage("请输入用户名和密码");
            return;
        }
        if (setupMode) {
            if (!/^[A-Za-z0-9._-]{1,32}$/.test(username)) {
                showMessage("用户名仅支持 1～32 位字母、数字、点、下划线或连字符");
                return;
            }
            if (password.length < 6) {
                showMessage("管理员密码至少需要 6 位字符");
                return;
            }
            if (password !== elements.confirm.value) {
                showMessage("两次输入的密码不一致");
                return;
            }
        }
        busy = true;
        elements.submit.disabled = true;
        elements.submit.textContent = setupMode ? "正在初始化…" : "正在登录…";
        try {
            const path = setupMode ? "/v1/auth/setup" : "/v1/auth/login";
            const result = await requestJson(path, {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ username, password })
            });
            window.location.replace(destinationForUser(result?.user));
        } catch (error) {
            showMessage(error instanceof Error ? error.message : "登录失败");
            if (error?.code === "setup_completed") {
                renderMode(false);
            }
        } finally {
            busy = false;
            elements.submit.disabled = false;
            elements.submit.textContent = setupMode ? "创建管理员并登录" : "登录";
        }
    }

    bindTheme();
    elements.form.addEventListener("submit", (event) => void handleSubmit(event));
    void loadSession();
})();
