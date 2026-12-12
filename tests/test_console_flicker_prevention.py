import shutil
import subprocess
from pathlib import Path

import pytest


WEB = Path(__file__).resolve().parents[1] / "src/main/resources/stowling-web"
NODE = shutil.which("node")


def test_pages_render_workspace_and_navigation_immediately_while_keeping_tab_animation() -> None:
    expected_pages = {
        "index.html": "dashboard",
        "coordinates.html": "coordinates",
        "tasks.html": "tasks",
        "backpack.html": "backpack",
        "storage.html": "storage",
        "category-zones.html": None,
    }
    for filename, active_page in expected_pages.items():
        html = (WEB / filename).read_text(encoding="utf-8")
        assert 'id="connection-shell" class="connection-shell connected"' in html
        assert 'id="workspace" class="workspace page-workspace" aria-hidden="false"' in html
        nav = html.split('<nav id="app-nav"', 1)[1].split("</nav>", 1)[0]
        for page in ("dashboard", "coordinates", "tasks", "backpack", "storage"):
            assert f'data-page="{page}"' in nav
        if active_page is None:
            assert 'aria-current="page"' not in nav
        else:
            assert f'data-page="{active_page}" aria-current="page"' in nav

    workbench = (WEB / "workbench.css").read_text(encoding="utf-8")
    assert "@keyframes workspace-tab-arrive" not in workbench
    assert "@view-transition" not in workbench
    assert "view-transition-name" not in workbench
    assert ':root[data-page-leaving="true"] body[data-page] :is(.console-canvas > main, .page-heading)' in workbench
    assert ':root[data-page-entering="true"] body[data-page] :is(.console-canvas > main, .page-heading)' in workbench
    assert ":is(.task-card-header, .pickup-task-header)" in workbench
    assert 'input.settings-switch[aria-busy="true"]' in workbench
    assert ".console-scroll {\n    flex: 1;\n    min-height: 0;\n    display: flex;\n    flex-direction: column;\n    overflow: auto;\n    scrollbar-gutter: stable;\n}" in workbench
    assert "body[data-page] .console-workspace > .topbar {" in workbench
    topbar_block = workbench.split("body[data-page] .console-workspace > .topbar {", 1)[1].split("}", 1)[0]
    assert "overflow-y: auto;" in topbar_block
    assert "scrollbar-gutter: stable;" in topbar_block

    pickup_css = (WEB / "pickup-task-settings.css").read_text(encoding="utf-8")
    assert ".pickup-task-module > .pickup-task-header:has(~ .pickup-task-body[hidden]) {" in pickup_css
    assert ".pickup-task-module > .pickup-task-header:has(+ .pickup-task-body[hidden])" not in pickup_css


def test_common_reuses_static_navigation_and_skips_loading_flash_on_initial_connect() -> None:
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
        dataset: {},
        attributes: {},
        listeners: {},
        children: [],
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
        append(...items) { this.children.push(...items); },
        replaceChildren(...items) { this.replaceCalls += 1; this.children = [...items]; },
        querySelector(selector) {
            if (selector.startsWith("#")) {
                const target = selector.slice(1);
                for (const child of this.children) {
                    if (child.id === target) return child;
                    const found = child.querySelector?.(selector);
                    if (found) return found;
                }
            }
            return null;
        },
        remove() {},
        after() {},
    };
    return node;
}

(async () => {
    const shell = makeNode("div", "connection-shell");
    shell.classList.add("connection-shell");
    shell.classList.add("connected");
    const workspace = makeNode("div", "workspace");
    workspace.setAttribute("aria-hidden", "false");
    const nav = makeNode("nav", "app-nav");
    const pages = ["dashboard", "coordinates", "tasks", "backpack", "storage"];
    for (const page of pages) {
        const link = makeNode("a");
        link.dataset.page = page;
        nav.append(link);
    }
    const originalLinks = [...nav.children];
    const label = makeNode("span", "connection-label");
    const dot = makeNode("span", "connection-dot");
    const toast = makeNode("div", "toast-region");
    const nodes = new Map([
        ["#connection-shell", shell],
        ["#workspace", workspace],
        ["#app-nav", nav],
        ["#connection-label", label],
        ["#connection-dot", dot],
        ["#toast-region", toast],
    ]);

    let resolveStatus;
    let mode = "pending";
    const document = {
        documentElement: {dataset: {theme: "green"}},
        body: {dataset: {page: "tasks"}, prepend() {}},
        createElement: (tag) => makeNode(tag),
        querySelector(selector) {
            if (nodes.has(selector)) return nodes.get(selector);
            return shell.querySelector(selector);
        },
    };
    const window = {
        addEventListener() {},
        setTimeout() { return 1; },
        clearTimeout() {},
    };
    const fetch = async () => {
        if (mode === "pending") {
            return await new Promise((resolve) => { resolveStatus = resolve; });
        }
        throw new Error("offline");
    };
    const context = vm.createContext({
        window, document, fetch, Headers, AbortController, Event, Promise, Map, Set, Object, String, Error,
    });
    vm.runInContext(commonSource, context);
    window.Stowling.mountPage("tasks");

    // Pre-rendered nav links are reused in place and workspace stays visible while /v1/status loads.
    assert.equal(nav.replaceCalls, 0);
    assert.deepEqual(nav.children, originalLinks);
    assert.equal(originalLinks[2].attributes["aria-current"], "page");
    assert.equal(workspace.attributes["aria-hidden"], "false");
    assert.equal(shell.classList.contains("connected"), true);

    resolveStatus({ok: true, status: 200, text: async () => JSON.stringify({state: "IDLE"})});
    await new Promise((resolve) => setImmediate(resolve));
    assert.equal(window.Stowling.isConnected(), true);
    assert.equal(workspace.attributes["aria-hidden"], "false");
    assert.equal(shell.classList.contains("connected"), true);
    assert.equal(label.textContent, "已连接");
})().catch((error) => {
    console.error(error);
    process.exit(1);
});
"""
    subprocess.run([str(NODE), "-e", script, str(WEB / "common.js")], check=True)


def test_refresh_cache_autosave_keeps_card_and_skips_reveal_replay() -> None:
    if NODE is None:
        pytest.skip("Node.js is required")
    script = r"""
const assert = require("node:assert/strict");

class Element extends EventTarget {
    children = [];
    dataset = {};
    value = "";
    checked = false;
    disabled = false;
    classList = {toggle() {}};
    get options() { return this.children; }
    get selectedOptions() { return this.children.filter((c) => c.selected); }
    append(...nodes) { this.children.push(...nodes); }
    replaceChildren(...nodes) { this.children = nodes; }
    querySelector() { return element("refresh-fieldset"); }
    querySelectorAll() {
        return [Object.assign(new Element(), {
            checked: true,
            dataset: {refreshKind: "chests"},
            labels: [{textContent: "箱子"}],
        })];
    }
    setAttribute() {}
    focus() {}
}

const elements = new Map();
function element(id) {
    if (!elements.has(id)) elements.set(id, new Element());
    return elements.get(id);
}
globalThis.document = Object.assign(new EventTarget(), {
    getElementById: element,
    createElementNS() { return new Element(); },
    createElement() { return new Element(); },
});
globalThis.Option = class extends Element {
    constructor(text, value) { super(); this.textContent = text; this.value = value; }
};
globalThis.CustomEvent = class extends Event {
    constructor(type, options) { super(type, options); this.detail = options.detail; }
};

let task = {
    id: "refresh-1",
    name: "刷新主仓",
    steps: [{id: "s1", moduleId: "REFRESH_CONTAINER_CACHE", parameters: {targetRefs: JSON.stringify(["region:stock"])}}],
};
const revealCalls = [];
const changedDetails = [];
let connect;
let pendingAutosave;
let finishPut;
let fieldsetDisabledDuringPut = null;

globalThis.window = {
    addEventListener() {},
    setTimeout(callback) { pendingAutosave = callback; return 1; },
    clearTimeout() { pendingAutosave = undefined; },
    StowlingResourcePicker: {
        load: async () => ({regions: [{id: "stock", name: "主仓"}], categoryZones: []}),
        group: () => {},
    },
    StowlingTaskSelect: {create: () => ({refresh() {}})},
    StowlingSettings: {
        switchControl: (input) => input,
        bindDisclosure: () => ({setExpanded() {}}),
        reveal(body, expanded) { revealCalls.push([body.id, expanded]); },
    },
    Stowling: {
        isConnected: () => true,
        onConnected: (cb) => { connect = cb; },
        element: (tag, css, textContent) => Object.assign(new Element(), {textContent}),
        handleError(error) { throw error; },
        showToast() {},
        request(path, options) {
            if (!options) {
                return Promise.resolve({revision: "r1", tasks: [task], schedules: {}, enabledSchedules: []});
            }
            fieldsetDisabledDuringPut = element("refresh-fieldset").disabled;
            return new Promise((resolve) => { finishPut = resolve; });
        },
    },
};
document.addEventListener("stowling:tasks-changed", (event) => changedDetails.push(event.detail));

(async () => {
    require(process.argv[2]);
    require(process.argv[1]);
    await connect();
    const list = element("refresh-cache-list");
    const card = list.children[0];
    const [, expand] = card.children[0].children;
    expand.dispatchEvent(new Event("click"));
    revealCalls.length = 0;

    element("refresh-category-storage-only").checked = true;
    element("refresh-cache-form").dispatchEvent(new Event("input"));
    pendingAutosave();
    assert.equal(fieldsetDisabledDuringPut, false);

    finishPut({revision: "r2", taskId: "refresh-1", tasks: [task], schedules: {}, enabledSchedules: []});
    await new Promise((resolve) => setImmediate(resolve));

    assert.equal(list.children[0], card);
    assert.equal(revealCalls.some(([id, exp]) => id === "refresh-cache-body-refresh-1" && exp === false), false);
    assert.equal(changedDetails.length, 1);
    assert.equal(changedDetails[0].action, "update");
    assert.equal(changedDetails[0].source, "refresh-cache");
})().catch((error) => {
    console.error(error);
    process.exit(1);
});
"""
    subprocess.run(
        [str(NODE), "-e", script, str(WEB / "refresh-cache-ui.js"), str(WEB / "task-autosave.js")],
        check=True,
    )


def test_auto_eat_autosave_keeps_card_and_skips_reveal_replay() -> None:
    if NODE is None:
        pytest.skip("Node.js is required")
    script = r"""
const assert = require("node:assert/strict");

class Element extends EventTarget {
    children = [];
    dataset = {};
    value = "";
    valueAsNumber = 18;
    checked = false;
    disabled = false;
    classList = {toggle() {}};
    append(...nodes) { this.children.push(...nodes); }
    prepend(...nodes) { this.children.unshift(...nodes); }
    replaceChildren(...nodes) { this.children = nodes; }
    querySelector() { return element("auto-eat-fieldset"); }
    checkValidity() { return true; }
    setAttribute() {}
    removeAttribute() {}
    focus() {}
}

const elements = new Map();
function element(id) {
    if (!elements.has(id)) elements.set(id, new Element());
    return elements.get(id);
}
globalThis.document = Object.assign(new EventTarget(), {
    getElementById: element,
    createElementNS() { return new Element(); },
    createElement() { return new Element(); },
});
globalThis.Option = class extends Element {
    constructor(text, value) { super(); this.textContent = text; this.value = value; }
};
globalThis.CustomEvent = class extends Event {
    constructor(type, options) { super(type, options); this.detail = options.detail; }
};

const task = {
    id: "eat-1",
    settings: {
        name: "自动进食",
        enabled: false,
        foodItemId: "minecraft:bread",
        foodLevelThreshold: 18,
        intervalSeconds: 60,
        priority: "URGENT",
        autoRefill: false,
        refillCount: 64,
    },
};
const revealCalls = [];
const changedDetails = [];
let connect;
let pendingAutosave;
let finishPut;
let fieldsetDisabledDuringPut = null;

globalThis.window = {
    addEventListener() {},
    setTimeout(callback) { pendingAutosave = callback; return 1; },
    clearTimeout() { pendingAutosave = undefined; },
    StowlingTaskSelect: {create: () => ({refresh() {}})},
    StowlingSettings: {
        switchControl: (input) => input,
        reveal(body, expanded) { revealCalls.push([body.id, expanded]); },
    },
    Stowling: {
        isConnected: () => true,
        onConnected: (cb) => { connect = cb; },
        element: (tag, css, textContent) => Object.assign(new Element(), {textContent}),
        handleError(error) { throw error; },
        showToast() {},
        request(path, options) {
            if (path === "/v1/coordinates") return Promise.resolve({coordinates: []});
            if (!options) return Promise.resolve({revision: "r1", items: [task]});
            fieldsetDisabledDuringPut = element("auto-eat-fieldset").disabled;
            return new Promise((resolve) => { finishPut = resolve; });
        },
    },
};
document.addEventListener("stowling:tasks-changed", (event) => changedDetails.push(event.detail));

(async () => {
    require(process.argv[2]);
    require(process.argv[1]);
    await connect();
    const list = element("auto-eat-list");
    const card = list.children[0];
    const [, expand] = card.children[0].children;
    expand.dispatchEvent(new Event("click"));
    revealCalls.length = 0;

    element("auto-eat-refill").checked = true;
    element("auto-eat-form").dispatchEvent(new Event("input"));
    pendingAutosave();
    assert.equal(fieldsetDisabledDuringPut, false);

    finishPut({revision: "r2", taskId: "eat-1", items: [task]});
    await new Promise((resolve) => setImmediate(resolve));

    assert.equal(list.children[0], card);
    assert.equal(revealCalls.some(([id, exp]) => id === "auto-eat-task-body-eat-1" && exp === false), false);
    assert.equal(changedDetails.length, 1);
    assert.equal(changedDetails[0].action, "update");
    assert.equal(changedDetails[0].source, "auto-eat");
})().catch((error) => {
    console.error(error);
    process.exit(1);
});
"""
    subprocess.run(
        [str(NODE), "-e", script, str(WEB / "auto-eat-ui.js"), str(WEB / "task-autosave.js")],
        check=True,
    )


def test_auto_classify_switch_keeps_form_enabled_and_avoids_duplicate_monitor_refresh() -> None:
    if NODE is None:
        pytest.skip("Node.js is required")
    script = r"""
const assert = require("node:assert/strict");

class Element extends EventTarget {
    children = [];
    attributes = new Map();
    dataset = {};
    disabled = false;
    checked = false;
    value = "";
    classList = {add() {}, toggle() {}};
    append(...nodes) { this.children.push(...nodes); }
    prepend(...nodes) { this.children.unshift(...nodes); }
    get firstElementChild() { return this.children[0]; }
    get options() { return this.children; }
    get selectedOptions() { return this.options.filter((o) => o.selected); }
    replaceChildren(...nodes) { this.children = nodes; }
    setAttribute(key, value) { this.attributes.set(key, value); }
    removeAttribute(key) { this.attributes.delete(key); }
    closest() { return this; }
    querySelectorAll() { return []; }
    insertBefore() {}
}

const elements = new Map();
function element(selector) {
    if (!elements.has(selector)) elements.set(selector, new Element());
    return elements.get(selector);
}
globalThis.document = Object.assign(new EventTarget(), {
    querySelector: element,
    createElement: () => new Element(),
    createElementNS: () => new Element(),
});
globalThis.Option = Element;
globalThis.CustomEvent = class extends Event {
    constructor(type, options) { super(type, options); this.detail = options.detail; }
};

const item = {
    id: "pickup-1",
    name: "掉落物拾取",
    kind: "PICKUP",
    enabled: false,
    collectionEnabled: true,
    classificationAreas: [],
};
let connect;
let finishSwitch;
let switchEvents = 0;
let monitorRefreshes = 0;
globalThis.window = {
    Stowling: {
        isConnected: () => true,
        onConnected: (cb) => { connect = cb; },
        element: (tag, css, textContent) => Object.assign(new Element(), {textContent}),
        handleError(error) { throw error; },
        showToast() {},
        request(path, options) {
            if (options) {
                return new Promise((resolve) => { finishSwitch = resolve; });
            }
            return Promise.resolve({revision: "r1", items: [item], tasks: []});
        },
    },
    StowlingSettings: {
        reveal(body, expanded) { body.hidden = !expanded; },
        switchControl: (control) => control,
        disclosure: () => ({root: new Element(), summary: new Element()}),
    },
    StowlingResourcePicker: {
        load: async () => ({coordinates: [], regions: [], categoryZones: [], catalog: {}}),
        group: () => {},
    },
    StowlingTaskModel: {priorityLabel: () => "普通"},
    StowlingTaskCleanupSettings: {create: () => ({resources() {}, set() {}, read: () => ({})})},
    StowlingTaskAutosave: {create: () => ({cancel() {}, schedule() {}})},
    setInterval: () => 0,
};
document.addEventListener("stowling:task-switch-changed", () => { switchEvents += 1; });
document.addEventListener("stowling:monitor-refresh", () => { monitorRefreshes += 1; });

(async () => {
    const mockAutosave = window.StowlingTaskAutosave;
    window.addEventListener ??= () => {};
    require(require("node:path").join(require("node:path").dirname(process.argv[1]), "task-autosave.js"));
    window.StowlingTaskAutosave = mockAutosave;
    require(process.argv[1]);
    require(process.argv[2]);
    await connect();
    const list = element("#auto-task-list");
    const card = list.children[0];
    const [, expand, toggle] = card.children[0].children;
    expand.dispatchEvent(new Event("click"));

    toggle.checked = true;
    toggle.dispatchEvent(new Event("change"));
    assert.equal(toggle.disabled, true);
    assert.equal(toggle.attributes.get("aria-busy"), "true");
    assert.equal(element("#auto-task-fields").disabled, false);

    finishSwitch({revision: "r2", item: {...item, enabled: true}});
    await new Promise((resolve) => setImmediate(resolve));

    assert.equal(list.children[0], card);
    assert.equal(toggle.disabled, false);
    assert.equal(toggle.attributes.get("aria-busy"), "false");
    assert.equal(switchEvents, 1);
    assert.equal(monitorRefreshes, 0);
})().catch((error) => {
    console.error(error);
    process.exit(1);
});
"""
    subprocess.run(
        [
            str(NODE),
            "-e",
            script,
            str(WEB / "auto-classify-task-model.js"),
            str(WEB / "auto-classify-ui.js"),
        ],
        check=True,
    )


def test_task_modules_coordinate_single_open_card_via_shared_event() -> None:
    expected_sources = {
        "tasks.js": "move",
        "auto-classify-ui.js": "auto-classify",
        "auto-eat-ui.js": "auto-eat",
        "material-collection-ui.js": "material",
        "refresh-cache-ui.js": "refresh-cache",
        "craft-restock-ui.js": "craft-restock",
    }
    shared = (WEB / "task-autosave.js").read_text(encoding="utf-8")
    assert 'new CustomEvent("stowling:task-card-open"' in shared
    assert 'document.addEventListener("stowling:task-card-open"' in shared
    for filename, source in expected_sources.items():
        text = (WEB / filename).read_text(encoding="utf-8")
        assert "window.StowlingTaskEditor.create(" in text
        assert f'source: "{source}"' in text
        assert "page.claim()" in text
        assert "page.bindEntry(" in text

    if NODE is None:
        pytest.skip("Node.js is required")
    script = r"""
const assert = require("node:assert/strict");

class Element extends EventTarget {
    children = [];
    attributes = new Map();
    dataset = {};
    value = "";
    valueAsNumber = 18;
    checked = false;
    disabled = false;
    classList = {add() {}, toggle() {}};
    append(...nodes) { this.children.push(...nodes); }
    prepend(...nodes) { this.children.unshift(...nodes); }
    get firstElementChild() { return this.children[0]; }
    get options() { return this.children; }
    get selectedOptions() { return this.children.filter((c) => c.selected); }
    replaceChildren(...nodes) { this.children = nodes; }
    querySelector(selector) {
        if (selector === "fieldset") return element(this.id + "-fieldset");
        return element("fallback-fieldset");
    }
    querySelectorAll() { return []; }
    checkValidity() { return true; }
    setAttribute(key, value) { this.attributes.set(key, String(value)); }
    removeAttribute(key) { this.attributes.delete(key); }
    closest() { return this; }
    insertBefore() {}
    focus() {}
}

const elements = new Map();
function element(id) {
    const key = id.startsWith("#") ? id.slice(1) : id;
    if (!elements.has(key)) {
        const node = new Element();
        node.id = key;
        elements.set(key, node);
    }
    return elements.get(key);
}
globalThis.document = Object.assign(new EventTarget(), {
    getElementById: element,
    querySelector: element,
    createElement: () => new Element(),
    createElementNS: () => new Element(),
});
globalThis.Option = class extends Element {
    constructor(text, value) { super(); this.textContent = text; this.value = value; }
};
globalThis.CustomEvent = class extends Event {
    constructor(type, options) { super(type, options); this.detail = options.detail; }
};

const eatTask = {
    id: "eat-1",
    settings: {
        name: "自动进食", enabled: false, foodItemId: "minecraft:bread",
        foodLevelThreshold: 18, intervalSeconds: 60, priority: "URGENT",
        autoRefill: false, refillCount: 64,
    },
};
const pickupTask = {
    id: "pickup-1", name: "掉落物拾取", kind: "PICKUP",
    enabled: false, collectionEnabled: true, classificationAreas: [],
};
const connectors = [];
const expandedState = new Map();
globalThis.window = {
    addEventListener() {},
    setTimeout: () => 1,
    clearTimeout() {},
    setInterval: () => 0,
    StowlingTaskSelect: {create: () => ({refresh() {}})},
    StowlingResourcePicker: {
        load: async () => ({coordinates: [], regions: [], categoryZones: [], catalog: {}}),
        group: () => {},
    },
    StowlingTaskModel: {priorityLabel: () => "普通"},
    StowlingTaskCleanupSettings: {create: () => ({resources() {}, set() {}, read: () => ({})})},
    StowlingTaskAutosave: {create: () => ({cancel() {}, schedule() {}, flush() {}})},
    StowlingSettings: {
        switchControl: (input) => input,
        disclosure: () => ({root: new Element(), summary: new Element()}),
        reveal(body, expanded) {
            body.hidden = !expanded;
            if (body.id) expandedState.set(body.id, expanded);
        },
    },
    Stowling: {
        isConnected: () => true,
        onConnected: (cb) => connectors.push(cb),
        element: (tag, css, textContent) => Object.assign(new Element(), {textContent}),
        handleError(error) { throw error; },
        showToast() {},
        request(path) {
            if (path === "/v1/coordinates") return Promise.resolve({coordinates: []});
            if (path.includes("auto-eat")) return Promise.resolve({revision: "r1", items: [eatTask]});
            return Promise.resolve({revision: "r1", items: [pickupTask], tasks: []});
        },
    },
};

(async () => {
    const mockAutosave = window.StowlingTaskAutosave;
    window.addEventListener ??= () => {};
    require(require("node:path").join(require("node:path").dirname(process.argv[1]), "task-autosave.js"));
    window.StowlingTaskAutosave = mockAutosave;
    require(process.argv[1]);
    require(process.argv[2]);
    require(process.argv[3]);
    for (const connect of connectors) await connect();

    const pickupExpand = element("auto-task-list").children[0].children[0].children[1];
    const eatExpand = element("auto-eat-list").children[0].children[0].children[1];

    pickupExpand.dispatchEvent(new Event("click"));
    assert.equal(expandedState.get("auto-task-body-pickup-1"), true);
    assert.equal(expandedState.get("auto-eat-task-body-eat-1"), false);

    eatExpand.dispatchEvent(new Event("click"));
    assert.equal(expandedState.get("auto-eat-task-body-eat-1"), true);
    assert.equal(expandedState.get("auto-task-body-pickup-1"), false);

    pickupExpand.dispatchEvent(new Event("click"));
    assert.equal(expandedState.get("auto-task-body-pickup-1"), true);
    assert.equal(expandedState.get("auto-eat-task-body-eat-1"), false);
})().catch((error) => {
    console.error(error);
    process.exit(1);
});
"""
    subprocess.run(
        [
            str(NODE),
            "-e",
            script,
            str(WEB / "auto-classify-task-model.js"),
            str(WEB / "auto-classify-ui.js"),
            str(WEB / "auto-eat-ui.js"),
        ],
        check=True,
    )


def test_common_restores_shell_snapshot_before_status_returns() -> None:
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
                if (selector.startsWith(".") && child.className.split(/\s+/).includes(selector.slice(1))) return child;
                const found = child.querySelector?.(selector);
                if (found) return found;
            }
            return null;
        },
    };
    return node;
}

(async () => {
    const storage = new Map([[
        "stowling.shell-state",
        JSON.stringify({
            auth: {enabled: true, user: {id: "u1", username: "admin", admin: true, permissions: {}}},
            connected: true,
        }),
    ]]);
    const topbar = makeNode("div", "topbar-inner");
    const connection = makeNode("div", "connection-box");
    connection.className = "connection-state";
    const dot = makeNode("span", "connection-dot");
    dot.className = "status-dot offline";
    dot.classList.add("offline");
    const label = makeNode("span", "connection-label");
    label.textContent = "未连接";
    connection.append(dot, label);
    topbar.append(connection);

    const nav = makeNode("nav", "app-nav");
    for (const page of ["dashboard", "coordinates", "tasks", "backpack", "storage"]) {
        const link = makeNode("a");
        link.dataset.page = page;
        nav.append(link);
    }
    const shell = makeNode("div", "connection-shell");
    shell.classList.add("connected");
    const workspace = makeNode("div", "workspace");
    workspace.setAttribute("aria-hidden", "false");
    const root = makeNode("div", "root");
    root.append(topbar, nav, shell, workspace);

    let resolveStatus;
    const document = {
        documentElement: {dataset: {theme: "green", shellConnected: "true"}},
        body: {dataset: {page: "coordinates"}, prepend() {}},
        createElement: (tag) => makeNode(tag),
        createElementNS: (_ns, tag) => makeNode(tag),
        querySelector: (selector) => root.querySelector(selector),
    };
    const window = {
        addEventListener() {},
        setTimeout() { return 1; },
        clearTimeout() {},
        sessionStorage: {
            getItem: (key) => storage.has(key) ? storage.get(key) : null,
            setItem: (key, value) => storage.set(key, value),
            removeItem: (key) => storage.delete(key),
        },
    };
    const fetch = async () => await new Promise((resolve) => { resolveStatus = resolve; });
    const context = vm.createContext({
        window, document, fetch, Headers, AbortController, Event, Promise, Map, Set, Object, String, Error, JSON,
    });
    vm.runInContext(commonSource, context);
    window.Stowling.mountPage("coordinates");

    // Immediately hydrated from snapshot before /v1/status resolves: 6 links, auth controls, online badge.
    assert.equal(nav.children.length, 6);
    assert.equal(nav.children[5].dataset.page, "accounts");
    assert.ok(root.querySelector("#auth-user-controls"));
    assert.equal(label.textContent, "已连接");
    assert.equal(dot.classList.contains("online"), true);
    assert.equal(dot.classList.contains("offline"), false);
    const replaceBeforeResolve = nav.replaceCalls;

    resolveStatus({
        ok: true,
        status: 200,
        text: async () => JSON.stringify({
            state: "IDLE",
            auth: {enabled: true, user: {id: "u1", username: "admin", admin: true, permissions: {}}},
        }),
    });
    await new Promise((resolve) => setImmediate(resolve));

    // When /v1/status confirms the same user, nav is not rebuilt a second time.
    assert.equal(nav.replaceCalls, replaceBeforeResolve);
    assert.equal(label.textContent, "已连接");

    // Rapid sidebar clicks cancel intermediate navigation and fade straight to the final target.
    const timers = new Map();
    let nextTimer = 1;
    const navigated = [];
    window.setTimeout = (fn) => {
        const id = nextTimer++;
        timers.set(id, fn);
        return id;
    };
    window.clearTimeout = (id) => timers.delete(id);
    window.location = {assign: (href) => navigated.push(href)};
    const tasksLink = nav.children[2];
    const backpackLink = nav.children[3];
    tasksLink.href = "/tasks.html";
    tasksLink.getAttribute = (k) => (k === "href" ? "/tasks.html" : null);
    tasksLink.closest = () => tasksLink;
    backpackLink.href = "/backpack.html";
    backpackLink.getAttribute = (k) => (k === "href" ? "/backpack.html" : null);
    backpackLink.closest = () => backpackLink;

    nav.listeners.click({
        button: 0,
        defaultPrevented: false,
        target: tasksLink,
        preventDefault() {},
    });
    assert.equal(document.documentElement.dataset.pageLeaving, "true");
    assert.equal(storage.get("stowling.page-fade"), "1");
    assert.equal(timers.size, 1);

    nav.listeners.click({
        button: 0,
        defaultPrevented: false,
        target: backpackLink,
        preventDefault() {},
    });
    assert.equal(timers.size, 1);
    assert.equal(backpackLink.attributes["aria-current"], "page");
    assert.equal(tasksLink.attributes["aria-current"], undefined);
    for (const fn of timers.values()) fn();
    assert.deepEqual(navigated, ["/backpack.html"]);
})().catch((error) => {
    console.error(error);
    process.exit(1);
});
"""
    subprocess.run([str(NODE), "-e", script, str(WEB / "common.js")], check=True)
