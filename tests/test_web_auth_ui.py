import json
import shutil
import subprocess
from pathlib import Path

import pytest


ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "src" / "main" / "resources" / "stowling-web"
NODE = shutil.which("node")


def test_new_auth_assets_exist_and_js_files_have_valid_syntax() -> None:
    for filename in ("login.html", "login.js", "accounts.html", "accounts.js", "auth.css"):
        assert (WEB / filename).is_file(), f"Missing web asset: {filename}"

    if NODE is None:
        pytest.skip("Node.js is required")

    js_files = [
        "common.js",
        "login.js",
        "accounts.js",
        "dashboard.js",
        "backpack.js",
        "tasks.js",
        "auto-classify-ui.js",
        "auto-eat-ui.js",
        "material-collection-ui.js",
        "refresh-cache-ui.js",
        "coordinate-editor.js",
    ]
    for name in js_files:
        result = subprocess.run(
            [NODE, "--check", str(WEB / name)],
            capture_output=True,
            text=True,
            encoding="utf-8",
        )
        assert result.returncode == 0, f"Syntax check failed for {name}: {result.stderr}"


def test_common_auth_navigation_permissions_csrf_and_redirects() -> None:
    if NODE is None:
        pytest.skip("Node.js is required")

    script = r"""
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const commonSource = fs.readFileSync(process.argv[1], "utf8");

function makeNode(tag, id = "") {
    const classes = new Set();
    const node = {
        tagName: tag.toUpperCase(),
        id,
        className: "",
        textContent: "",
        href: "",
        type: "",
        hidden: false,
        disabled: false,
        dataset: {},
        attributes: {},
        listeners: {},
        children: [],
        parent: null,
        replaceCalls: 0,
        classList: {
            add(name) { classes.add(name); },
            remove(name) { classes.delete(name); },
            contains(name) { return classes.has(name); },
            toggle(name, force) {
                if (force) classes.add(name);
                else classes.delete(name);
            },
        },
        setAttribute(name, value) { this.attributes[name] = String(value); },
        removeAttribute(name) { delete this.attributes[name]; },
        addEventListener(type, handler) { this.listeners[type] = handler; },
        append(...items) {
            for (const item of items) {
                if (item && typeof item === "object") item.parent = node;
                this.children.push(item);
            }
        },
        prepend(...items) {
            for (const item of items) {
                if (item && typeof item === "object") item.parent = node;
            }
            this.children.unshift(...items);
        },
        before(...items) {
            if (!this.parent) return;
            const idx = this.parent.children.indexOf(this);
            for (const item of items) {
                if (item && typeof item === "object") item.parent = this.parent;
            }
            this.parent.children.splice(idx, 0, ...items);
        },
        after(...items) {
            if (!this.parent) return;
            const idx = this.parent.children.indexOf(this);
            for (const item of items) {
                if (item && typeof item === "object") item.parent = this.parent;
            }
            this.parent.children.splice(idx + 1, 0, ...items);
        },
        remove() {
            if (!this.parent) return;
            const idx = this.parent.children.indexOf(this);
            if (idx >= 0) this.parent.children.splice(idx, 1);
            this.parent = null;
        },
        replaceChildren(...items) {
            this.replaceCalls += 1;
            this.children = [];
            this.append(...items);
        },
        querySelector(selector) {
            for (const child of this.children) {
                if (!child || typeof child !== "object") continue;
                if (selector.startsWith("#") && child.id === selector.slice(1)) return child;
                if (selector.startsWith(".") && (child.className || "").split(/\s+/).includes(selector.slice(1))) return child;
                const nested = child.querySelector?.(selector);
                if (nested) return nested;
            }
            return null;
        },
    };
    return node;
}

async function runScenario({ page, statusCode = 200, statusBody, extraPost = false }) {
    const body = makeNode("body");
    const header = makeNode("header");
    const connState = makeNode("div");
    connState.className = "connection-state";
    const connDot = makeNode("span", "connection-dot");
    const connLabel = makeNode("span", "connection-label");
    connState.append(connDot, connLabel);
    header.append(connState);

    const main = makeNode("main");
    const shell = makeNode("div", "connection-shell");
    shell.classList.add("connection-shell");
    shell.classList.add("connected");
    const workspace = makeNode("div", "workspace");
    const nav = makeNode("nav", "app-nav");
    for (const p of ["dashboard", "coordinates", "tasks", "backpack", "storage"]) {
        const a = makeNode("a");
        a.dataset.page = p;
        a.href = p === "dashboard" ? "/index.html" : `/${p}.html`;
        nav.append(a);
    }
    workspace.append(nav);
    main.append(shell, workspace);
    body.append(header, main);

    const redirects = [];
    const fetchCalls = [];
    let connectedCalled = 0;

    const sandbox = {
        URL,
        Headers,
        AbortController,
        Event,
        Promise,
        Map,
        Set,
        Array,
        Object,
        String,
        Number,
        Boolean,
        Error,
        Date,
        Intl,
        JSON,
        setTimeout,
        clearTimeout,
        document: {
            body,
            documentElement: { dataset: { theme: "green" } },
            createElement: (tag) => makeNode(tag),
            querySelector(selector) {
                if (selector === "main") return main;
                if (selector === ".connection-state") return connState;
                if (selector === "#theme-toggle, .theme-picker") return header.querySelector("#theme-toggle");
                return body.querySelector(selector);
            },
        },
        window: {
            setTimeout,
            clearTimeout,
            addEventListener() {},
            localStorage: { setItem() {}, getItem() { return null; } },
            location: {
                pathname: page === "dashboard" ? "/index.html" : `/${page}.html`,
                replace(url) { redirects.push(url); },
            },
        },
        fetch: async (path, options) => {
            fetchCalls.push({
                path,
                method: options?.method || "GET",
                csrf: options?.headers?.get("X-Stowling-Client") || "",
            });
            if (path === "/v1/status") {
                return {
                    ok: statusCode >= 200 && statusCode < 300,
                    status: statusCode,
                    text: async () => JSON.stringify(statusBody),
                };
            }
            return {
                ok: true,
                status: 200,
                text: async () => JSON.stringify({ ok: true }),
            };
        },
    };
    sandbox.window.window = sandbox.window;
    sandbox.globalThis = sandbox;
    vm.runInNewContext(commonSource, sandbox);
    const S = sandbox.window.Stowling;
    S.onConnected(() => { connectedCalled += 1; });
    S.mountPage(page);
    await new Promise((resolve) => setTimeout(resolve, 20));
    if (extraPost) {
        await S.request("/v1/auth/logout", { method: "POST" });
    }
    return {
        navPages: nav.children.map((child) => child.dataset.page),
        navReplaceCalls: nav.replaceCalls,
        hasUserControls: Boolean(header.querySelector("#auth-user-controls")),
        hasDeniedPanel: Boolean(shell.querySelector("#denied-title")),
        redirects,
        fetchCalls,
        connectedCalled,
        authEnabled: S.authEnabled(),
        isAdmin: S.isAdmin(),
        canManageRuntime: S.canManageRuntime(),
        canRunMaterial: S.canRunTask("material_collection"),
        canEditMaterial: S.canEditTask("material_collection"),
        canViewMove: S.canViewTask("move"),
        canViewStorage: S.canViewPage("storage"),
        canEditCoords: S.canEditPage("coordinates"),
    };
}

(async () => {
    // 1. Default auth disabled: static nav untouched, no user controls
    const disabled = await runScenario({
        page: "dashboard",
        statusBody: { state: "IDLE", observedAt: "2026-01-01T00:00:00Z" },
    });
    assert.equal(disabled.authEnabled, false);
    assert.equal(disabled.isAdmin, true);
    assert.equal(disabled.navReplaceCalls, 0);
    assert.equal(disabled.hasUserControls, false);
    assert.equal(disabled.connectedCalled, 1);

    // 2. Auth enabled, limited friend on tasks page: filtered nav, CSRF header on POST
    const friend = await runScenario({
        page: "tasks",
        extraPost: true,
        statusBody: {
            state: "IDLE",
            observedAt: "2026-01-01T00:00:00Z",
            auth: {
                enabled: true,
                user: {
                    id: "u2",
                    username: "xiaoming",
                    admin: false,
                    permissions: {
                        pages: { dashboard: "none", storage: "view", backpack: "none", coordinates: "none" },
                        tasks: { move: "none", auto_classify: "none", auto_eat: "none", material_collection: "run", refresh_cache: "none" },
                    },
                },
            },
        },
    });
    assert.equal(friend.authEnabled, true);
    assert.equal(friend.isAdmin, false);
    assert.equal(friend.canManageRuntime, false);
    assert.deepEqual(friend.navPages, ["tasks", "storage"]);
    assert.equal(friend.hasUserControls, true);
    assert.equal(friend.canRunMaterial, true);
    assert.equal(friend.canEditMaterial, false);
    assert.equal(friend.canViewMove, false);
    assert.equal(friend.canViewStorage, true);
    assert.equal(friend.canEditCoords, false);
    assert.equal(friend.connectedCalled, 1);
    const postCall = friend.fetchCalls.find((c) => c.method === "POST");
    assert.equal(postCall.csrf, "web");

    // 3. Friend landing on /index.html without dashboard permission redirects to /tasks.html
    const redirected = await runScenario({
        page: "dashboard",
        statusBody: {
            state: "IDLE",
            auth: {
                enabled: true,
                user: {
                    id: "u2",
                    username: "xiaoming",
                    admin: false,
                    permissions: {
                        pages: { dashboard: "none", storage: "view", backpack: "none", coordinates: "none" },
                        tasks: { move: "none", auto_classify: "none", auto_eat: "none", material_collection: "run", refresh_cache: "none" },
                    },
                },
            },
        },
    });
    assert.deepEqual(redirected.redirects, ["/tasks.html"]);
    assert.equal(redirected.connectedCalled, 0);

    // 4. Friend landing on unauthorized /coordinates.html gets denied panel and skips page load
    const denied = await runScenario({
        page: "coordinates",
        statusBody: {
            state: "IDLE",
            auth: {
                enabled: true,
                user: {
                    id: "u2",
                    username: "xiaoming",
                    admin: false,
                    permissions: {
                        pages: { dashboard: "none", storage: "view", backpack: "none", coordinates: "none" },
                        tasks: { move: "none" },
                    },
                },
            },
        },
    });
    assert.equal(denied.hasDeniedPanel, true);
    assert.equal(denied.connectedCalled, 0);

    // 5. Admin sees accounts tab in nav
    const admin = await runScenario({
        page: "dashboard",
        statusBody: {
            state: "IDLE",
            auth: {
                enabled: true,
                user: { id: "u1", username: "owner", admin: true, permissions: { pages: {}, tasks: {} } },
            },
        },
    });
    assert.deepEqual(admin.navPages, ["dashboard", "coordinates", "tasks", "backpack", "storage", "accounts"]);
    assert.equal(admin.isAdmin, true);
    assert.equal(admin.canManageRuntime, true);

    // 6. Unauthenticated 401 redirects to /login.html
    const unauth = await runScenario({
        page: "dashboard",
        statusCode: 401,
        statusBody: { error: { code: "auth_required", message: "请先登录" }, setupRequired: false },
    });
    assert.deepEqual(unauth.redirects, ["/login.html"]);
    process.stdout.write(JSON.stringify({ ok: true }));
})();
"""
    result = subprocess.run(
        [NODE, "-e", script, str(WEB / "common.js")],
        check=True,
        capture_output=True,
        text=True,
        encoding="utf-8",
    )
    assert json.loads(result.stdout) == {"ok": True}


def test_accounts_page_dynamically_renders_future_task_modules_from_schema() -> None:
    if NODE is None:
        pytest.skip("Node.js is required")

    script = r"""
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const accountsSource = fs.readFileSync(process.argv[1], "utf8");

function makeNode(tag, id = "") {
    const classes = new Set();
    const node = {
        tagName: tag.toUpperCase(),
        id,
        className: "",
        textContent: "",
        value: "",
        checked: false,
        hidden: false,
        disabled: false,
        required: false,
        placeholder: "",
        title: "",
        dataset: {},
        attributes: {},
        listeners: {},
        children: [],
        classList: {
            add(n) { classes.add(n); },
            remove(n) { classes.delete(n); },
            toggle(n, f) { if (f) classes.add(n); else classes.delete(n); },
        },
        setAttribute(k, v) { this.attributes[k] = String(v); },
        addEventListener(type, fn) { this.listeners[type] = fn; },
        append(...items) { this.children.push(...items); },
        replaceChildren(...items) { this.children = [...items]; },
        focus() {},
        select() {},
    };
    return node;
}

const byId = new Map();
const getEl = (selector) => {
    const id = selector.startsWith("#") ? selector.slice(1) : selector;
    if (!byId.has(id)) byId.set(id, makeNode("div", id));
    return byId.get(id);
};

let onConnectedHandler = null;
const sandbox = {
    Map, Set, Array, Object, String, Number, Boolean, Error, Uint8Array, Promise, JSON,
    document: {
        createElement: (tag) => makeNode(tag),
        querySelector: getEl,
        querySelectorAll: () => [],
    },
    window: {
        location: { origin: "https://example.ts.net" },
        crypto: { getRandomValues(arr) { arr.fill(42); return arr; } },
        confirm: () => true,
        Stowling: {
            isConnected: () => true,
            currentUser: () => ({ id: "admin-1", username: "admin", admin: true }),
            element(tag, cls = "", text = "") {
                const n = makeNode(tag);
                n.className = cls;
                n.textContent = text;
                return n;
            },
            emptyState: (msg) => makeNode("div"),
            showToast() {},
            handleError(e) { throw e; },
            onConnected(fn) { onConnectedHandler = fn; },
            mountPage() {},
            async request(path) {
                assert.equal(path, "/v1/admin/users");
                return {
                    users: [
                        {
                            id: "u-friend",
                            username: "friend",
                            admin: false,
                            enabled: true,
                            note: "测试",
                            permissions: {
                                pages: { storage: "view" },
                                tasks: { material_collection: "run" },
                            },
                        },
                    ],
                    schema: {
                        pages: [
                            { id: "storage", label: "库存管理", levels: ["none", "view"] },
                        ],
                        tasks: [
                            { id: "material_collection", label: "自动收集材料", levels: ["none", "view", "run", "edit"] },
                            { id: "future_selling", label: "售卖弹性物资", levels: ["none", "view", "run", "edit"] },
                        ],
                    },
                };
            },
        },
    },
};
sandbox.globalThis = sandbox;
vm.runInNewContext(accountsSource, sandbox);

(async () => {
    onConnectedHandler();
    await new Promise((resolve) => setTimeout(resolve, 20));
    const taskRows = getEl("#perm-tasks-list").children;
    assert.deepEqual(
        taskRows.map((row) => row.dataset.moduleId),
        ["material_collection", "future_selling"]
    );
    const futureRow = taskRows[1];
    const buttons = futureRow.children[1].children;
    const pressed = buttons.find((b) => b.attributes["aria-pressed"] === "true");
    assert.equal(pressed.dataset.level, "none");
    process.stdout.write(JSON.stringify({ ok: true }));
})();
"""
    result = subprocess.run(
        [NODE, "-e", script, str(WEB / "accounts.js")],
        check=True,
        capture_output=True,
        text=True,
        encoding="utf-8",
    )
    assert json.loads(result.stdout) == {"ok": True}
