import shutil
import subprocess
from pathlib import Path

import pytest


ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "src" / "main" / "resources" / "stowling-web"
NODE = shutil.which("node")
pytestmark = pytest.mark.skipif(NODE is None, reason="Node.js is required")


def test_phase4_sse_push_multitab_sharing_failover_fallback_and_auth_expired() -> None:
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

const flush = async () => {
    for (let i = 0; i < 4; i++) await new Promise((r) => setImmediate(r));
};

function createBrowserEnv() {
    const storageMap = new Map();
    const localStorage = {
        getItem(k) { return storageMap.has(k) ? storageMap.get(k) : null; },
        setItem(k, v) { storageMap.set(k, String(v)); },
        removeItem(k) { storageMap.delete(k); },
    };
    const channelsByName = new Map();
    class FakeBroadcastChannel {
        constructor(name) {
            this.name = name;
            this.closed = false;
            this.onmessage = null;
            if (!channelsByName.has(name)) channelsByName.set(name, new Set());
            channelsByName.get(name).add(this);
        }
        postMessage(data) {
            if (this.closed) return;
            const peers = channelsByName.get(this.name) || new Set();
            for (const peer of [...peers]) {
                if (peer === this || peer.closed) continue;
                if (typeof peer.onmessage === "function") {
                    peer.onmessage({ data: structuredClone(data) });
                }
            }
        }
        close() {
            this.closed = true;
            channelsByName.get(this.name)?.delete(this);
        }
    }

    const openedSources = [];
    class FakeEventSource {
        constructor(url) {
            this.url = url;
            this.closed = false;
            this.listeners = new Map();
            this.onerror = null;
            openedSources.push(this);
        }
        addEventListener(type, fn) {
            if (!this.listeners.has(type)) this.listeners.set(type, []);
            this.listeners.get(type).push(fn);
        }
        emit(type, payload) {
            if (this.closed) return;
            const data = typeof payload === "string" ? payload : JSON.stringify(payload);
            for (const fn of this.listeners.get(type) || []) {
                fn({ data });
            }
        }
        triggerError() {
            if (this.closed) return;
            if (typeof this.onerror === "function") this.onerror(new Error("stream error"));
        }
        close() { this.closed = true; }
    }

    let statusHandler = () => ({ ok: true, status: 200, body: { state: "IDLE" } });
    let versionsHandler = () => ({ ok: true, status: 200, body: { active: false, versions: { runtime: 1, auth: 1 } } });

    function createTab(pageName = "dashboard") {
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
        const fakeClearTimeout = (id) => timers.delete(id);

        const docListeners = new Map();
        const winListeners = new Map();
        const fetchPaths = [];
        const redirects = [];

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
        const win = {
            EventSource: FakeEventSource,
            BroadcastChannel: FakeBroadcastChannel,
            setTimeout: fakeSetTimeout,
            clearTimeout: fakeClearTimeout,
            addEventListener(type, fn) {
                if (!winListeners.has(type)) winListeners.set(type, []);
                winListeners.get(type).push(fn);
            },
            localStorage,
            location: {
                pathname: pageName === "dashboard" ? "/index.html" : `/${pageName}.html`,
                replace(url) { redirects.push(url); },
            },
        };
        const sandbox = {
            URL, Headers, AbortController, Event, Promise, Map, Set, Array, Object, String, Number, Boolean, Error, Date, Intl, JSON, Math,
            EventSource: FakeEventSource,
            BroadcastChannel: FakeBroadcastChannel,
            setTimeout: fakeSetTimeout,
            clearTimeout: fakeClearTimeout,
            document: doc,
            window: win,
            fetch: async (path) => {
                fetchPaths.push(path);
                const res = path === "/v1/status" ? statusHandler()
                    : path === "/v1/sync-versions" ? versionsHandler()
                    : { ok: true, status: 200, body: {} };
                return {
                    ok: res.ok,
                    status: res.status,
                    text: async () => JSON.stringify(res.body),
                };
            },
        };
        sandbox.window.window = sandbox.window;
        sandbox.globalThis = sandbox;
        vm.runInNewContext(commonSource, sandbox);
        return {
            S: sandbox.window.Stowling,
            doc,
            timers,
            fetchPaths,
            redirects,
            fireWindow(type) {
                for (const fn of winListeners.get(type) || []) fn(new Event(type));
            },
            findTimer(delay) {
                const matches = [...timers.values()].filter((t) => t.delay === delay);
                return matches.length > 0 ? matches[matches.length - 1] : undefined;
            },
            runTimer(timer) {
                timers.delete(timer.id);
                timer.fn();
            },
        };
    }

    return {
        createTab,
        openedSources,
        setStatusHandler(fn) { statusHandler = fn; },
        setVersionsHandler(fn) { versionsHandler = fn; },
    };
}

(async () => {
    // Scenario 1: Two tabs share ONE SSE connection, hidden tab skips work until visible, leader close -> failover
    const env = createBrowserEnv();
    const tab1 = env.createTab("dashboard");
    const tab2 = env.createTab("tasks");
    const tab1Events = [];
    const tab2Events = [];

    tab1.S.watchSync({
        domains: ["runtime", "anomalies"],
        onChange: (changed) => tab1Events.push([...changed].sort()),
    });
    tab2.S.watchSync({
        domains: ["runtime", "scans"],
        onChange: (changed) => tab2Events.push([...changed].sort()),
    });

    tab1.S.mountPage("dashboard");
    await flush();
    assert.equal(env.openedSources.length, 1, "Leader tab1 should open 1 EventSource");
    assert.equal(env.openedSources[0].url, "/v1/sync-events");
    assert.equal(tab1.fetchPaths.filter((p) => p === "/v1/sync-versions").length, 0, "Healthy SSE should not poll");

    // Initial baseline frame arrives on leader
    env.openedSources[0].emit("sync", { active: false, versions: { runtime: 10, anomalies: 1, scans: 0, auth: 1 } });
    await flush();
    assert.deepEqual(tab1Events, [], "Baseline frame must not trigger redundant onChange");

    // Tab 2 connects -> becomes follower, opens ZERO EventSource, receives leader's snapshot
    tab2.S.mountPage("tasks");
    await flush();
    assert.equal(env.openedSources.length, 1, "Follower tab2 must reuse tab1 SSE connection");
    assert.deepEqual(tab2Events, [], "Follower baseline must not trigger redundant onChange");
    assert.equal(tab2.findTimer(6000), undefined, "Follower must not poll while leader SSE is healthy");

    // Push update arrives on leader -> BOTH tabs receive it immediately without polling
    env.openedSources[0].emit("sync", { active: true, versions: { runtime: 11, anomalies: 1, scans: 0, auth: 1 } });
    await flush();
    assert.deepEqual(tab1Events, [["runtime"]]);
    assert.deepEqual(tab2Events, [["runtime"]]);
    assert.equal(tab1.fetchPaths.filter((p) => p === "/v1/sync-versions").length, 0);
    assert.equal(tab2.fetchPaths.filter((p) => p === "/v1/sync-versions").length, 0);

    // Hide tab2 while pushes arrive -> tab2 skips onChange while hidden, applies immediately on visible with 0 polls
    tab2.doc.visibilityState = "hidden";
    tab2.doc.dispatchEvent(new Event("visibilitychange"));
    env.openedSources[0].emit("sync", { active: true, versions: { runtime: 12, anomalies: 1, scans: 2, auth: 1 } });
    await flush();
    assert.deepEqual(tab1Events, [["runtime"], ["runtime"]]);
    assert.deepEqual(tab2Events, [["runtime"]], "Hidden tab2 must not trigger onChange while hidden");

    tab2.doc.visibilityState = "visible";
    tab2.doc.dispatchEvent(new Event("visibilitychange"));
    await flush();
    assert.deepEqual(tab2Events, [["runtime"], ["runtime", "scans"]], "Visible tab2 reconciles missed domains immediately");
    assert.equal(tab2.fetchPaths.filter((p) => p === "/v1/sync-versions").length, 0, "Healthy SSE reconciliation needs 0 polls");

    // Close leader tab1 -> tab2 immediately takes over and opens 1 new EventSource
    tab1.fireWindow("beforeunload");
    await flush();
    assert.equal(env.openedSources[0].closed, true);
    assert.equal(env.openedSources.length, 2, "Tab2 should seamlessly take over leadership");
    env.openedSources[1].emit("sync", { active: true, versions: { runtime: 13, anomalies: 1, scans: 2, auth: 1 } });
    await flush();
    assert.deepEqual(tab2Events, [["runtime"], ["runtime", "scans"], ["runtime"]]);

    // Scenario 2: Disconnect falls back to polling + backoff reconnect + reconciles on reconnect
    env.setVersionsHandler(() => ({
        ok: true,
        status: 200,
        body: { active: true, versions: { runtime: 14, anomalies: 1, scans: 2, auth: 1 } },
    }));
    env.openedSources[1].triggerError();
    await flush();
    assert.equal(env.openedSources[1].closed, true);
    assert.equal(tab2.fetchPaths.filter((p) => p === "/v1/sync-versions").length, 1, "Disconnect triggers fallback sync-versions check");
    assert.deepEqual(tab2Events[tab2Events.length - 1], ["runtime"]);
    const reconnect1 = tab2.findTimer(2000);
    assert.ok(reconnect1, "First SSE reconnect backoff should be 2000ms");

    // Run first reconnect -> fails -> second backoff is 4000ms
    tab2.runTimer(reconnect1);
    await flush();
    assert.equal(env.openedSources.length, 3);
    env.openedSources[2].triggerError();
    await flush();
    const reconnect2 = tab2.findTimer(4000);
    assert.ok(reconnect2, "Second SSE reconnect backoff should be 4000ms");

    // Run second reconnect -> succeeds -> receives new frame & stops polling
    tab2.runTimer(reconnect2);
    await flush();
    assert.equal(env.openedSources.length, 4);
    env.openedSources[3].emit("sync", { active: false, versions: { runtime: 15, anomalies: 1, scans: 2, auth: 1 } });
    await flush();
    assert.deepEqual(tab2Events[tab2Events.length - 1], ["runtime"]);
    assert.equal(tab2.findTimer(6000), undefined, "Polling timer must clear once SSE reconnects");

    // Scenario 3: auth-expired closes stream and redirects to /login.html on 401
    env.setStatusHandler(() => ({
        ok: false,
        status: 401,
        body: { error: { code: "auth_required", message: "login required" } },
    }));
    env.openedSources[3].emit("auth-expired", {});
    await flush();
    assert.equal(env.openedSources[3].closed, true);
    assert.deepEqual(tab2.redirects, ["/login.html"]);

    // Scenario 4: 404 mock disables SSE cleanly with zero reconnect timers
    const env404 = createBrowserEnv();
    env404.setVersionsHandler(() => ({ ok: false, status: 404, body: { error: { code: "not_found" } } }));
    const tab404 = env404.createTab("dashboard");
    tab404.S.watchSync({ domains: ["runtime"], onChange: () => {} });
    tab404.S.mountPage("dashboard");
    await flush();
    assert.equal(env404.openedSources.length, 1);
    env404.openedSources[0].triggerError();
    await flush();
    assert.equal(tab404.findTimer(2000), undefined, "404 server should disable SSE retries cleanly");
})().catch((err) => {
    console.error(err);
    process.exit(1);
});
"""
    subprocess.run([str(NODE), "-e", script, str(WEB / "common.js")], check=True)
