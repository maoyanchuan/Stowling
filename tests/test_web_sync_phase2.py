import json
import shutil
import subprocess
from pathlib import Path

import pytest


ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "src" / "main" / "resources" / "stowling-web"
NODE = shutil.which("node")
pytestmark = pytest.mark.skipif(NODE is None, reason="Node.js is required")


def test_sync_js_files_have_valid_syntax() -> None:
    for name in ("common.js", "dashboard.js", "tasks.js", "backpack.js", "storage.js"):
        result = subprocess.run(
            [str(NODE), "--check", str(WEB / name)],
            capture_output=True,
            text=True,
            encoding="utf-8",
        )
        assert result.returncode == 0, f"Syntax check failed for {name}: {result.stderr}"


def test_common_watch_sync_versions_visibility_debounce_restart_and_auth() -> None:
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
        dataset: {},
        attributes: {},
        listeners: {},
        children: [],
        parent: null,
        classList: {
            add(name) { classes.add(name); },
            remove(name) { classes.delete(name); },
            contains(name) { return classes.has(name); },
            toggle(name, force) { if (force) classes.add(name); else classes.delete(name); },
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
        replaceChildren(...items) { this.children = []; this.append(...items); },
        querySelector(selector) {
            for (const child of this.children) {
                if (!child || typeof child !== "object") continue;
                if (selector.startsWith("#") && child.id === selector.slice(1)) return child;
                if (selector.startsWith(".") && (child.className || "").split(/\s+/).includes(selector.slice(1))) return child;
                const found = child.querySelector?.(selector);
                if (found) return found;
            }
            return null;
        },
    };
    return node;
}

(async () => {
    const body = makeNode("body");
    const header = makeNode("header");
    const connState = makeNode("div");
    connState.className = "connection-state";
    connState.append(makeNode("span", "connection-dot"), makeNode("span", "connection-label"));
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

    const timers = new Map();
    let nextTimerId = 1;
    const fakeSetTimeout = (fn, delay) => {
        const id = nextTimerId++;
        timers.set(id, { id, fn, delay });
        return id;
    };
    const fakeClearTimeout = (id) => {
        timers.delete(id);
    };

    let syncPayload = {
        active: false,
        versions: { runtime: 10, anomalies: 2, warehouse: 4, auth: 1 },
    };
    let statusPayload = {
        state: "IDLE",
        auth: {
            enabled: true,
            user: {
                id: "u1",
                username: "alice",
                admin: false,
                permissions: { pages: { dashboard: "view", storage: "view" }, tasks: {} },
            },
        },
    };
    const docListeners = new Map();
    const doc = {
        body,
        visibilityState: "visible",
        documentElement: { dataset: { theme: "green" } },
        createElement: (tag) => makeNode(tag),
        querySelector(selector) {
            if (selector === "main") return main;
            if (selector === ".connection-state") return connState;
            return body.querySelector(selector);
        },
        addEventListener(type, fn) {
            if (!docListeners.has(type)) docListeners.set(type, []);
            docListeners.get(type).push(fn);
        },
        dispatchEvent(event) {
            for (const fn of docListeners.get(event.type) || []) fn(event);
        },
    };
    const fetchPaths = [];
    const win = {
        setTimeout: fakeSetTimeout,
        clearTimeout: fakeClearTimeout,
        addEventListener() {},
        localStorage: { setItem() {}, getItem() { return null; } },
        location: { pathname: "/index.html", replace() {} },
    };
    const sandbox = {
        URL, Headers, AbortController, Event, Promise, Map, Set, Array, Object, String, Number, Boolean, Error, Date, Intl, JSON,
        setTimeout: fakeSetTimeout,
        clearTimeout: fakeClearTimeout,
        document: doc,
        window: win,
        fetch: async (path) => {
            fetchPaths.push(path);
            if (path === "/v1/status") {
                return { ok: true, status: 200, text: async () => JSON.stringify(statusPayload) };
            }
            if (path === "/v1/sync-versions") {
                return { ok: true, status: 200, text: async () => JSON.stringify(syncPayload) };
            }
            return { ok: true, status: 200, text: async () => "{}" };
        },
    };
    sandbox.window.window = sandbox.window;
    sandbox.globalThis = sandbox;
    vm.runInNewContext(commonSource, sandbox);

    const S = sandbox.window.Stowling;
    const runtimeEvents = [];
    const warehouseEvents = [];
    S.watchSync({
        domains: ["runtime", "anomalies"],
        busyIntervalMs: 1200,
        idleIntervalMs: 6000,
        onChange: (changed) => { runtimeEvents.push(changed ? [...changed].sort() : null); },
    });
    const warehouseHandle = S.watchSync({
        domains: ["warehouse"],
        busyIntervalMs: 2500,
        idleIntervalMs: 8000,
        debounceMs: 2500,
        onChange: (changed) => { warehouseEvents.push(changed ? [...changed].sort() : null); },
    });

    const flushMicrotasks = async () => {
        for (let i = 0; i < 4; i++) await new Promise((resolve) => setImmediate(resolve));
    };
    const activeSyncTimer = () => [...timers.values()].find((t) => t.delay !== 12000 && t.delay !== 2500);
    const debounceTimer = () => [...timers.values()].find((t) => t.delay === 2500);

    S.mountPage("dashboard");
    await flushMicrotasks();

    // Baseline recorded without firing onChange; idle delay = min(6000, 8000) = 6000ms
    assert.deepEqual(runtimeEvents, []);
    assert.deepEqual(warehouseEvents, []);
    assert.equal(activeSyncTimer().delay, 6000);

    // 1. Unchanged versions -> no callbacks fired
    const t1 = activeSyncTimer();
    timers.delete(t1.id);
    t1.fn();
    await flushMicrotasks();
    assert.deepEqual(runtimeEvents, []);
    assert.deepEqual(warehouseEvents, []);

    // 2. Active flips to true & runtime resets (process restart 10 -> 1) -> fires runtime only, delay switches to 1200ms
    syncPayload = { active: true, versions: { runtime: 1, anomalies: 2, warehouse: 4, auth: 1 } };
    const t2 = activeSyncTimer();
    timers.delete(t2.id);
    t2.fn();
    await flushMicrotasks();
    assert.deepEqual(runtimeEvents, [["runtime"]]);
    assert.deepEqual(warehouseEvents, []);
    assert.equal(activeSyncTimer().delay, 1200);

    // 3. Rapid warehouse updates coalesce under 2500ms debounce
    syncPayload = { active: true, versions: { runtime: 1, anomalies: 2, warehouse: 5, auth: 1 } };
    const t3 = activeSyncTimer();
    timers.delete(t3.id);
    t3.fn();
    await flushMicrotasks();
    assert.deepEqual(warehouseEvents, []);
    const d1 = debounceTimer();
    assert.ok(d1, "debounce timer should be scheduled");

    syncPayload = { active: true, versions: { runtime: 1, anomalies: 2, warehouse: 8, auth: 1 } };
    const t4 = activeSyncTimer();
    timers.delete(t4.id);
    t4.fn();
    await flushMicrotasks();
    assert.equal(debounceTimer().id, d1.id, "subsequent change reuses coalescing window without starving");
    assert.deepEqual(warehouseEvents, []);

    timers.delete(d1.id);
    d1.fn();
    await flushMicrotasks();
    assert.deepEqual(warehouseEvents, [["warehouse"]]);

    // 4. Hidden tab cancels timer; becoming visible immediately checks once
    doc.visibilityState = "hidden";
    doc.dispatchEvent(new Event("visibilitychange"));
    assert.equal(activeSyncTimer(), undefined);

    const beforeVisibleSyncCount = fetchPaths.filter((p) => p === "/v1/sync-versions").length;
    syncPayload = { active: false, versions: { runtime: 1, anomalies: 3, warehouse: 8, auth: 1 } };
    doc.visibilityState = "visible";
    doc.dispatchEvent(new Event("visibilitychange"));
    await flushMicrotasks();
    const afterVisibleSyncCount = fetchPaths.filter((p) => p === "/v1/sync-versions").length;
    assert.equal(afterVisibleSyncCount, beforeVisibleSyncCount + 1);
    assert.deepEqual(runtimeEvents, [["runtime"], ["anomalies"]]);
    assert.equal(activeSyncTimer().delay, 6000);

    // 5. cancelPending cancels queued warehouse debounce
    syncPayload = { active: false, versions: { runtime: 1, anomalies: 3, warehouse: 9, auth: 1 } };
    const t5 = activeSyncTimer();
    timers.delete(t5.id);
    t5.fn();
    await flushMicrotasks();
    assert.ok(debounceTimer());
    warehouseHandle.cancelPending();
    assert.equal(debounceTimer(), undefined);

    // 6. Auth version change triggers permission recheck and revokes access when dashboard permission removed
    statusPayload = {
        state: "IDLE",
        auth: {
            enabled: true,
            user: {
                id: "u1",
                username: "alice",
                admin: false,
                permissions: { pages: { dashboard: "none", storage: "view" }, tasks: {} },
            },
        },
    };
    syncPayload = { active: false, versions: { runtime: 1, anomalies: 3, warehouse: 9, auth: 2 } };
    const t6 = activeSyncTimer();
    timers.delete(t6.id);
    t6.fn();
    await flushMicrotasks();
    assert.ok(shell.querySelector("#denied-title"), "revoked dashboard permission should show denied view");
    assert.equal(activeSyncTimer(), undefined, "sync loop should stop after access denied");
})().catch((err) => {
    console.error(err);
    process.exit(1);
});
"""
    subprocess.run([str(NODE), "-e", script, str(WEB / "common.js")], check=True)


def test_storage_preserves_expanded_details_and_uses_force_on_manual_refresh() -> None:
    script = r"""
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");

require(process.argv[1]);

class Element {
    constructor(text = "") {
        this.textContent = text;
        this.value = "";
        this.open = false;
        this.disabled = false;
        this.children = [];
        this.listeners = {};
        this.classList = new Set();
        this.classList.remove = this.classList.delete.bind(this.classList);
    }
    append(...nodes) { this.children.push(...nodes); }
    replaceChildren(...nodes) { this.children = nodes; }
    setAttribute(name, value) { this[name] = value; }
    addEventListener(type, callback) { this.listeners[type] = callback; }
}

const controls = new Map();
const requests = [];
let watchOptions = null;
let cancelCount = 0;
let itemCount = 64;
const makeSnapshot = () => ({
    state: "READY",
    message: "已读取",
    readAt: "2026-12-09T12:00:00Z",
    areas: [],
    containers: [
        {
            id: "chest-1",
            name: "箱子",
            dimension: "minecraft:overworld",
            positions: [{ x: 1, y: 64, z: 1 }],
            fullBoxes: 0,
            partialBoxes: 0,
            emptyBoxes: 0,
            items: [
                { key: "stone", itemId: "minecraft:stone", name: "石头", loose: itemCount, boxed: 0 },
                { key: "oak_log", itemId: "minecraft:oak_log", name: "橡木原木", loose: 16, boxed: 0 },
            ],
        },
    ],
});

globalThis.Option = Element;
globalThis.document = {
    createElement() { return new Element(); },
    querySelector(selector) {
        if (!controls.has(selector)) controls.set(selector, new Element());
        return controls.get(selector);
    },
};
let connectedCb = null;
globalThis.window = {
    Stowling: {
        element(tag, className, text) { return new Element(text); },
        isConnected() { return true; },
        async request(path) {
            requests.push(path);
            return makeSnapshot();
        },
        async itemIcon() { return ""; },
        formatDate() { return "12:00:00"; },
        onConnected(cb) { connectedCb = cb; },
        handleError() {},
        mountPage() {},
        watchSync(options) {
            watchOptions = options;
            return {
                cancelPending() { cancelCount += 1; },
                stop() {},
                checkNow() { return Promise.resolve(); },
                setActiveHint() {},
            };
        },
    },
};

vm.runInThisContext(fs.readFileSync(process.argv[2], "utf8"));

(async () => {
    assert.ok(watchOptions, "storage should register watchSync");
    assert.deepEqual(watchOptions.domains, ["warehouse"]);
    assert.equal(watchOptions.debounceMs, 2500);

    await connectedCb();
    assert.deepEqual(requests, ["/v1/warehouse-inventory"]);

    const list = controls.get("#inventory-list");
    assert.equal(list.children.length, 2);
    // Expand the first item ("stone")
    const firstCard = list.children[0];
    firstCard.open = true;
    firstCard.listeners.toggle();
    assert.equal(list.children[1].open, false);

    // Background sync refreshes data with updated item count -> expanded card stays open!
    itemCount = 128;
    await watchOptions.onChange(new Set(["warehouse"]), { active: true, versions: { warehouse: 2 } });
    assert.deepEqual(requests, ["/v1/warehouse-inventory", "/v1/warehouse-inventory"]);
    assert.equal(list.children[0].open, true, "expanded item card should remain open after refresh");
    assert.equal(list.children[1].open, false, "collapsed item card should remain collapsed");

    // Manual refresh button cancels pending debounce and requests ?force=true
    controls.get("#refresh-storage-button").listeners.click();
    await Promise.resolve();
    await Promise.resolve();
    assert.equal(cancelCount, 1);
    assert.equal(requests[2], "/v1/warehouse-inventory?force=true");
})().catch((err) => {
    console.error(err);
    process.exit(1);
});
"""
    subprocess.run(
        [str(NODE), "-e", script, str(WEB / "warehouse-model.js"), str(WEB / "storage.js")],
        check=True,
    )
