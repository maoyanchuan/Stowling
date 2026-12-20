(() => {
    "use strict";

    const S = window.Stowling;
    const LEVEL_LABELS = new Map([
        ["none", "无权限"],
        ["view", "仅查看"],
        ["run", "可运行"],
        ["edit", "可编辑"]
    ]);

    const elements = {
        list: document.querySelector("#accounts-list"),
        count: document.querySelector("#accounts-count"),
        search: document.querySelector("#accounts-search"),
        summary: document.querySelector("#accounts-list-summary"),
        newButton: document.querySelector("#new-account-button"),
        editorTitle: document.querySelector("#account-editor-title"),
        form: document.querySelector("#account-form"),
        username: document.querySelector("#account-username"),
        note: document.querySelector("#account-note"),
        password: document.querySelector("#account-password"),
        passwordLabel: document.querySelector("#account-password-label"),
        passwordHelp: document.querySelector("#account-password-help"),
        generatePassword: document.querySelector("#generate-password-button"),
        enabled: document.querySelector("#account-enabled"),
        admin: document.querySelector("#account-admin"),
        adminNote: document.querySelector("#admin-full-access-note"),
        permissionsEditor: document.querySelector("#permissions-editor"),
        pagesList: document.querySelector("#perm-pages-list"),
        tasksList: document.querySelector("#perm-tasks-list"),
        formMessage: document.querySelector("#account-form-message"),
        saveButton: document.querySelector("#save-account-button"),
        cancelButton: document.querySelector("#cancel-edit-button"),
        existingActions: document.querySelector("#existing-account-actions"),
        revokeButton: document.querySelector("#revoke-sessions-button"),
        deleteButton: document.querySelector("#delete-account-button"),
        copyBox: document.querySelector("#credential-copy-box"),
        copyText: document.querySelector("#credential-copy-text"),
        copyButton: document.querySelector("#credential-copy-button")
    };

    let users = [];
    let schema = { pages: [], tasks: [] };
    let selectedId = null;
    let searchQuery = "";
    let draft = createEmptyDraft();
    let busy = false;
    let lastCredentialText = "";

    function createEmptyDraft() {
        const pages = {};
        const tasks = {};
        for (const item of schema.pages) {
            pages[item.id] = "none";
        }
        for (const item of schema.tasks) {
            tasks[item.id] = "none";
        }
        return {
            id: null,
            username: "",
            note: "",
            password: "",
            enabled: true,
            admin: false,
            permissions: { pages, tasks }
        };
    }

    /** @param {object} user */
    function draftFromUser(user) {
        const base = createEmptyDraft();
        base.id = user.id;
        base.username = String(user.username || "");
        base.note = String(user.note || "");
        base.password = "";
        base.enabled = user.enabled !== false;
        base.admin = user.admin === true;
        for (const item of schema.pages) {
            const level = user.permissions?.pages?.[item.id];
            base.permissions.pages[item.id] = item.levels.includes(level) ? level : "none";
        }
        for (const item of schema.tasks) {
            const level = user.permissions?.tasks?.[item.id];
            base.permissions.tasks[item.id] = item.levels.includes(level) ? level : "none";
        }
        return base;
    }

    /** @param {string} text @param {boolean} isError */
    function showMessage(text, isError = false) {
        elements.formMessage.textContent = text;
        elements.formMessage.classList.toggle("error", Boolean(text) && isError);
    }

    /** @param {string} username @param {string} password */
    function showCopyCredentials(username, password) {
        if (!password) {
            lastCredentialText = "";
            elements.copyBox.hidden = true;
            return;
        }
        const origin = window.location.origin;
        lastCredentialText = `Stowling 控制台地址：${origin}\n用户名：${username}\n密码：${password}`;
        elements.copyText.textContent = `已保存账号「${username}」，本次设置的密码仅现在可复制。`;
        elements.copyBox.hidden = false;
    }

    function generateRandomPassword() {
        const alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
        const bytes = new Uint8Array(12);
        window.crypto.getRandomValues(bytes);
        let value = "";
        for (const byte of bytes) {
            value += alphabet[byte % alphabet.length];
        }
        elements.password.value = value;
        draft.password = value;
        elements.password.focus();
        elements.password.select();
    }

    /** @param {object} user */
    function summarizePermissions(user) {
        if (user.admin) {
            return "管理员 · 全部页面与任务模块";
        }
        const activePages = schema.pages
            .filter((item) => (user.permissions?.pages?.[item.id] || "none") !== "none")
            .map((item) => item.label);
        const activeTasks = schema.tasks
            .filter((item) => (user.permissions?.tasks?.[item.id] || "none") !== "none")
            .map((item) => item.label);
        const parts = [];
        if (activePages.length > 0) parts.push(`页面：${activePages.join("、")}`);
        if (activeTasks.length > 0) parts.push(`任务：${activeTasks.join("、")}`);
        return parts.length > 0 ? parts.join(" · ") : "未分配任何模块权限";
    }

    function renderUserList() {
        elements.list.replaceChildren();
        const enabledCount = users.filter((user) => user.enabled).length;
        if (elements.count) {
            elements.count.textContent = String(users.length);
        }
        elements.summary.textContent = `共 ${users.length} 个账号 · ${enabledCount} 个已启用`;
        if (users.length === 0) {
            elements.list.append(S.emptyState("暂无账号记录。"));
            return;
        }
        const keyword = searchQuery.trim().toLowerCase();
        const filtered = keyword
            ? users.filter((user) => `${user.username || ""} ${user.note || ""}`.toLowerCase().includes(keyword))
            : users;
        if (filtered.length === 0) {
            elements.list.append(S.emptyState("没有找到匹配的账号。"));
            return;
        }
        const me = S.currentUser();
        for (const user of filtered) {
            const li = document.createElement("li");
            const button = S.element("button", "account-list-button");
            button.type = "button";
            button.dataset.userId = user.id;
            if (user.id === selectedId) {
                button.classList.add("active");
            }

            const top = S.element("div", "account-list-top");
            top.append(S.element("span", "account-list-name", user.username));

            const badges = S.element("div", "account-badges");
            if (me && me.id === user.id) {
                badges.append(S.element("span", "account-badge", "当前登录"));
            }
            if (user.admin) {
                badges.append(S.element("span", "account-badge account-badge--admin", "管理员"));
            }
            if (!user.enabled) {
                badges.append(S.element("span", "account-badge account-badge--disabled", "已停用"));
            }
            top.append(badges);

            const metaText = user.note
                ? `${user.note} · ${summarizePermissions(user)}`
                : summarizePermissions(user);
            button.append(top, S.element("p", "account-list-meta", metaText));
            button.addEventListener("click", () => selectUser(user.id));
            li.append(button);
            elements.list.append(li);
        }
    }

    /**
     * @param {HTMLElement} container
     * @param {"pages" | "tasks"} group
     * @param {Array<{id: string, label: string, levels: string[]}>} items
     */
    function renderPermissionGroup(container, group, items) {
        container.replaceChildren();
        for (const item of items) {
            const row = S.element("div", "perm-row");
            row.dataset.moduleGroup = group;
            row.dataset.moduleId = item.id;

            const info = S.element("div", "perm-row-info");
            info.append(S.element("strong", "", item.label));

            const segmented = S.element("div", "perm-segmented");
            segmented.setAttribute("role", "group");
            segmented.setAttribute("aria-label", `${item.label}权限`);

            const current = draft.permissions[group][item.id] || "none";
            for (const level of item.levels) {
                const option = S.element(
                    "button",
                    "perm-option",
                    LEVEL_LABELS.get(level) || level
                );
                option.type = "button";
                option.dataset.level = level;
                option.setAttribute("aria-pressed", String(current === level));
                option.disabled = busy;
                option.addEventListener("click", () => {
                    draft.permissions[group][item.id] = level;
                    renderPermissionGroup(container, group, items);
                });
                segmented.append(option);
            }

            row.append(info, segmented);
            container.append(row);
        }
    }

    function renderEditor() {
        const isExisting = Boolean(draft.id);
        const me = S.currentUser();
        const isSelf = Boolean(isExisting && me && me.id === draft.id);

        elements.editorTitle.textContent = isExisting
            ? `编辑账号：${draft.username}`
            : "新建账号";
        elements.username.value = draft.username;
        elements.username.disabled = busy || isExisting;
        elements.note.value = draft.note;
        elements.note.disabled = busy;
        elements.password.value = draft.password;
        elements.password.disabled = busy;
        elements.password.required = !isExisting;
        elements.passwordLabel.textContent = isExisting ? "重置密码（留空不修改）" : "初始密码";
        elements.passwordHelp.textContent = isExisting
            ? "留空则保留原密码；填入新密码并保存会立即让该账号原有会话下线。"
            : "至少 6 位字符。保存后会以加盐哈希存储，不再显示明文。";
        elements.password.placeholder = isExisting ? "留空则不修改密码" : "至少 6 位字符";
        elements.generatePassword.disabled = busy;

        elements.enabled.checked = draft.enabled;
        elements.enabled.disabled = busy;
        elements.admin.checked = draft.admin;
        elements.admin.disabled = busy;

        elements.adminNote.hidden = !draft.admin;
        elements.permissionsEditor.hidden = draft.admin;

        renderPermissionGroup(elements.pagesList, "pages", schema.pages);
        renderPermissionGroup(elements.tasksList, "tasks", schema.tasks);

        elements.saveButton.disabled = busy;
        elements.saveButton.textContent = isExisting ? "保存修改" : "创建账号";
        elements.cancelButton.disabled = busy;
        elements.existingActions.hidden = !isExisting;
        elements.revokeButton.disabled = busy;
        elements.deleteButton.disabled = busy || isSelf;
        elements.deleteButton.title = isSelf ? "不能删除当前登录的管理员账号" : "";
    }

    /** @param {string | null} userId */
    function selectUser(userId) {
        selectedId = userId;
        const found = userId ? users.find((item) => item.id === userId) : null;
        draft = found ? draftFromUser(found) : createEmptyDraft();
        showMessage("");
        elements.copyBox.hidden = true;
        renderUserList();
        renderEditor();
    }

    /** @param {string} preset */
    function applyPreset(preset) {
        for (const item of schema.pages) {
            draft.permissions.pages[item.id] = "none";
        }
        for (const item of schema.tasks) {
            draft.permissions.tasks[item.id] = "none";
        }
        if (preset === "storage-only") {
            if ("storage" in draft.permissions.pages) draft.permissions.pages.storage = "view";
        } else if (preset === "viewer") {
            if ("dashboard" in draft.permissions.pages) draft.permissions.pages.dashboard = "view";
            if ("storage" in draft.permissions.pages) draft.permissions.pages.storage = "view";
        } else if (preset === "task-runner") {
            if ("dashboard" in draft.permissions.pages) draft.permissions.pages.dashboard = "view";
            if ("storage" in draft.permissions.pages) draft.permissions.pages.storage = "view";
            for (const item of schema.tasks) {
                if (item.levels.includes("run")) {
                    draft.permissions.tasks[item.id] = "run";
                }
            }
        }
        renderEditor();
    }

    async function loadUsers() {
        if (!S.isConnected()) return;
        try {
            const payload = await S.request("/v1/admin/users");
            users = Array.isArray(payload?.users) ? payload.users : [];
            schema = {
                pages: Array.isArray(payload?.schema?.pages) ? payload.schema.pages : [],
                tasks: Array.isArray(payload?.schema?.tasks) ? payload.schema.tasks : []
            };
            if (selectedId && users.some((item) => item.id === selectedId)) {
                draft = draftFromUser(users.find((item) => item.id === selectedId));
            } else if (users.length > 0 && selectedId === null && !draft.username) {
                selectedId = users[0].id;
                draft = draftFromUser(users[0]);
            } else {
                draft = createEmptyDraft();
            }
            renderUserList();
            renderEditor();
        } catch (error) {
            elements.summary.textContent = "读取账号列表失败";
            S.handleError(error, "读取账号失败");
        }
    }

    async function handleSave(event) {
        event.preventDefault();
        if (busy) return;
        showMessage("");
        const isExisting = Boolean(draft.id);
        const username = elements.username.value.trim();
        const note = elements.note.value.trim();
        const password = elements.password.value;
        const enabled = elements.enabled.checked;
        const admin = elements.admin.checked;

        if (!isExisting) {
            if (!/^[A-Za-z0-9._-]{1,32}$/.test(username)) {
                showMessage("用户名仅支持 1～32 位字母、数字、点、下划线或连字符", true);
                return;
            }
            if (password.length < 6) {
                showMessage("初始密码至少需要 6 位字符", true);
                return;
            }
        } else if (password && password.length < 6) {
            showMessage("新密码至少需要 6 位字符", true);
            return;
        }

        busy = true;
        renderEditor();
        try {
            let saved;
            if (isExisting) {
                const body = {
                    admin,
                    enabled,
                    note,
                    permissions: draft.permissions
                };
                if (password) {
                    body.password = password;
                }
                saved = await S.request(`/v1/admin/users/${encodeURIComponent(draft.id)}`, {
                    method: "PUT",
                    headers: { "Content-Type": "application/json" },
                    body: JSON.stringify(body)
                });
                S.showToast(`已更新账号「${saved.username}」`);
            } else {
                saved = await S.request("/v1/admin/users", {
                    method: "POST",
                    headers: { "Content-Type": "application/json" },
                    body: JSON.stringify({
                        username,
                        password,
                        admin,
                        enabled,
                        note,
                        permissions: draft.permissions
                    })
                });
                S.showToast(`已创建账号「${saved.username}」`);
            }
            selectedId = saved.id;
            await loadUsers();
            showCopyCredentials(saved.username, password);
            showMessage("已保存并立即生效。", false);
        } catch (error) {
            const msg = error instanceof Error ? error.message : "保存失败";
            showMessage(msg, true);
            S.handleError(error, "保存账号失败");
        } finally {
            busy = false;
            renderEditor();
        }
    }

    async function handleRevokeSessions() {
        if (busy || !draft.id) return;
        busy = true;
        renderEditor();
        try {
            await S.request(`/v1/admin/users/${encodeURIComponent(draft.id)}/revoke-sessions`, {
                method: "POST"
            });
            S.showToast(`已将「${draft.username}」全部会话强制下线`);
            showMessage("已强制下线该账号的所有会话。", false);
        } catch (error) {
            S.handleError(error, "强制下线失败");
        } finally {
            busy = false;
            renderEditor();
        }
    }

    async function handleDelete() {
        if (busy || !draft.id) return;
        if (!window.confirm(`确定删除账号「${draft.username}」吗？删除后其所有会话将立即失效。`)) {
            return;
        }
        busy = true;
        renderEditor();
        try {
            const removedName = draft.username;
            await S.request(`/v1/admin/users/${encodeURIComponent(draft.id)}`, {
                method: "DELETE"
            });
            selectedId = null;
            draft = createEmptyDraft();
            elements.copyBox.hidden = true;
            S.showToast(`已删除账号「${removedName}」`);
            await loadUsers();
        } catch (error) {
            S.handleError(error, "删除账号失败");
        } finally {
            busy = false;
            renderEditor();
        }
    }

    elements.search?.addEventListener("input", () => {
        searchQuery = elements.search.value;
        renderUserList();
    });
    elements.newButton.addEventListener("click", () => {
        selectedId = null;
        draft = createEmptyDraft();
        showMessage("");
        elements.copyBox.hidden = true;
        renderUserList();
        renderEditor();
        elements.username.focus();
    });
    elements.generatePassword.addEventListener("click", generateRandomPassword);
    elements.username.addEventListener("input", () => {
        draft.username = elements.username.value;
    });
    elements.note.addEventListener("input", () => {
        draft.note = elements.note.value;
    });
    elements.password.addEventListener("input", () => {
        draft.password = elements.password.value;
    });
    elements.enabled.addEventListener("change", () => {
        draft.enabled = elements.enabled.checked;
    });
    elements.admin.addEventListener("change", () => {
        draft.admin = elements.admin.checked;
        renderEditor();
    });
    elements.cancelButton.addEventListener("click", () => selectUser(selectedId));
    elements.revokeButton.addEventListener("click", () => void handleRevokeSessions());
    elements.deleteButton.addEventListener("click", () => void handleDelete());
    elements.copyButton.addEventListener("click", async () => {
        if (!lastCredentialText) return;
        try {
            await navigator.clipboard.writeText(lastCredentialText);
            S.showToast("已复制登录地址与账号密码");
        } catch {
            S.showToast("浏览器未允许自动复制，请手动记录密码", true);
        }
    });
    for (const presetButton of document.querySelectorAll("[data-preset]")) {
        presetButton.addEventListener("click", () => {
            applyPreset(String(presetButton.dataset.preset || ""));
        });
    }
    elements.form.addEventListener("submit", (event) => void handleSave(event));

    S.onConnected(() => loadUsers());
    S.mountPage("accounts");
})();
