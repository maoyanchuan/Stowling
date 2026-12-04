import re
import shutil
import subprocess
from pathlib import Path

import pytest


WEB = Path(__file__).resolve().parents[1] / "src/main/resources/stowling-web"
NODE = shutil.which("node")
RUNNER = r"""
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const themeSource = fs.readFileSync(process.argv[1], "utf8");
const commonSource = fs.readFileSync(process.argv[2], "utf8");
const saved = new Map();
/** @param {string} page @param {boolean} blocked @param {boolean} header @returns {object} */
function openPage(page, blocked = false, header = true) {
    const root = {dataset: {theme: "green"}};
    const nodes = new Map();
    const events = {};
    /** @param {string} tag @returns {object} */
    function element(tag) {
        return {
            tagName: tag,
            attributes: {},
            listeners: {},
            children: [],
            /** @param {...object} children @returns {void} */
            append(...children) { this.children.push(...children); },
            /** @param {string} name @param {string} value @returns {void} */
            setAttribute(name, value) { this.attributes[name] = value; },
            /** @param {string} type @param {Function} handler @returns {void} */
            addEventListener(type, handler) { this.listeners[type] = handler; },
            /** @param {string} value @returns {void} */
            set id(value) { nodes.set(`#${value}`, this); },
        };
    }
    const connection = {
        /** @param {object} controls @returns {void} */
        before(controls) { this.controls = controls; },
    };
    const document = {
        documentElement: root,
        body: {dataset: {}},
        createElement: element,
        /** @param {string} selector @returns {object | null} */
        querySelector(selector) {
            if (selector === ".connection-state") return header ? connection : null;
            return nodes.get(selector) || null;
        },
    };
    const window = {
        localStorage: {
            /** @param {string} key @returns {string | null} */
            getItem(key) {
                if (blocked) throw new Error("Storage blocked");
                return saved.get(key) ?? null;
            },
            /** @param {string} key @param {string} value @returns {void} */
            setItem(key, value) {
                if (blocked) throw new Error("Storage blocked");
                saved.set(key, value);
            },
        },
        /** @param {string} type @param {Function} handler @returns {void} */
        addEventListener(type, handler) { events[type] = handler; },
        setTimeout() { return 0; },
        clearTimeout() {},
    };
    const context = vm.createContext({window, document});
    vm.runInContext(themeSource, context);
    const firstPaintTheme = root.dataset.theme;
    vm.runInContext(commonSource, context);
    window.Stowling.mountPage(page);
    return {root, firstPaintTheme, button: nodes.get("#theme-toggle"), events, connection};
}
eval(process.argv[3]);
"""


def run_theme(expression: str) -> None:
    if NODE is None:
        pytest.skip("Node.js is required")
    subprocess.run(
        [str(NODE), "-e", RUNNER, str(WEB / "theme.js"), str(WEB / "common.js"), expression],
        check=True,
        capture_output=True,
        encoding="utf-8",
    )


def test_theme_button_switches_without_auth_and_remembers_across_pages() -> None:
    run_theme("""
        const tasks = openPage("tasks");
        assert.equal(tasks.firstPaintTheme, "green");
        assert.equal(tasks.root.dataset.theme, "green");
        assert.equal(tasks.button.textContent, "主题：浅绿");
        assert.equal(tasks.button.type, "button");
        assert.equal(tasks.button.attributes["aria-pressed"], "true");
        assert.equal(tasks.button.attributes["aria-label"], "浅绿色主题");
        assert.deepEqual(tasks.connection.controls.children, [tasks.button, tasks.connection]);
        tasks.button.listeners.click();
        assert.equal(tasks.root.dataset.theme, "gray");
        assert.equal(tasks.button.textContent, "主题：深灰");
        assert.equal(tasks.button.attributes["aria-pressed"], "false");
        assert.equal(saved.get("stowling.theme"), "gray");
        const storage = openPage("storage");
        assert.equal(storage.firstPaintTheme, "gray");
        assert.equal(storage.root.dataset.theme, "gray");
        storage.button.listeners.click();
        for (const page of ["dashboard", "coordinates", "category-zones", "backpack"]) {
            assert.equal(openPage(page).root.dataset.theme, "green");
        }
    """)


def test_theme_follows_changes_and_removal_in_other_tabs() -> None:
    run_theme("""
        const page = openPage("tasks");
        page.events.storage({key: "unrelated", newValue: "gray"});
        assert.equal(page.root.dataset.theme, "green");
        page.events.storage({key: "stowling.theme", newValue: "gray"});
        assert.equal(page.root.dataset.theme, "gray");
        assert.equal(page.button.attributes["aria-pressed"], "false");
        page.events.storage({key: "stowling.theme", newValue: null});
        assert.equal(page.root.dataset.theme, "green");
        page.events.storage({key: "stowling.theme", newValue: "gray"});
        page.events.storage({key: null, newValue: null});
        assert.equal(page.root.dataset.theme, "green");
    """)


def test_invalid_saved_theme_and_blocked_storage_allow_switching() -> None:
    run_theme("""
        saved.set("stowling.theme", "invalid");
        assert.equal(openPage("tasks").firstPaintTheme, "green");
        const page = openPage("coordinates", true);
        assert.equal(page.firstPaintTheme, "green");
        assert.equal(page.root.dataset.theme, "green");
        page.button.listeners.click();
        assert.equal(page.root.dataset.theme, "gray");
        page.button.listeners.click();
        assert.equal(page.root.dataset.theme, "green");
        const withoutHeader = openPage("dashboard", false, false);
        assert.equal(withoutHeader.button, undefined);
    """)


def test_workbench_uses_soft_utility_light_and_neutral_gray_dark_palettes() -> None:
    workbench = (WEB / "workbench.css").read_text(encoding="utf-8")
    dark = workbench.split(":root {", 1)[1].split("}", 1)[0]
    light = workbench.split(':root[data-theme="green"] {', 1)[1].split("}", 1)[0]
    dark_tokens = dict(re.findall(r"(--[\w-]+):\s*([^;]+);", dark))
    light_tokens = dict(re.findall(r"(--[\w-]+):\s*([^;]+);", light))

    assert light_tokens["--bg"] == "#eeefe7"
    assert light_tokens["--panel"] == "#fffef8"
    assert light_tokens["--accent"] == "#2d5b63"
    assert light_tokens["--sidebar-ground"] == "#e4e8de"
    assert "color-scheme: light;" in light
    assert "--theme-grid: none;" in light

    assert dark_tokens["--bg"] == "#17181a"
    assert dark_tokens["--panel"] == "#222427"
    assert dark_tokens["--accent"] == "#c6cad2"
    assert dark_tokens["--sidebar-ground"] == "#1c1e21"
    for name in ("--bg", "--panel", "--panel-solid", "--sidebar-ground", "--accent", "--accent-soft",
                 "--theme-switch-on", "--theme-switch-off", "--texture-dot"):
        raw = dark_tokens[name].lstrip("#")
        r, g, b = int(raw[0:2], 16), int(raw[2:4], 16), int(raw[4:6], 16)
        assert g <= max(r, b), f"Dark gray token {name}={dark_tokens[name]} should not have green tint"

    assert "background: var(--theme-page, var(--bg));" in workbench
    assert "background-color: var(--bg);" in workbench
    assert ".console-sidebar {" in workbench
    assert ".console-drawer {" in workbench


def test_sidebar_collapse_state_restores_before_paint_from_theme_script() -> None:
    run_theme("""
        saved.set("stowling.sidebar", "compact");
        const tasks = openPage("tasks");
        assert.equal(tasks.root.dataset.sidebar, "compact");
        saved.delete("stowling.sidebar");
        const coords = openPage("coordinates");
        assert.equal(coords.root.dataset.sidebar, undefined);
    """)


def test_navigation_motion_avoids_cross_document_snapshots() -> None:
    workbench = (WEB / "workbench.css").read_text(encoding="utf-8")
    common = (WEB / "common.js").read_text(encoding="utf-8")

    assert "link.dataset.page = item.page;" in common
    assert "@view-transition" not in workbench
    assert "view-transition-name" not in workbench
    assert "@keyframes workspace-tab-arrive" not in workbench
    assert "@keyframes workspace-arrive" not in workbench
    assert 'font-family: Inter, "Segoe UI", "Microsoft YaHei", system-ui, sans-serif;' in workbench
    assert "body[data-page] button:active:not(:disabled) {\n    transform: none;\n}" in workbench
    assert "body[data-page] input.settings-switch::after," in workbench
    assert "transition: transform 160ms ease-out;" in workbench


def test_pages_restore_theme_before_styles_and_show_static_loading_state() -> None:
    pages = (
        "index.html",
        "coordinates.html",
        "tasks.html",
        "backpack.html",
        "storage.html",
        "accounts.html",
        "category-zones.html",
    )

    for page in pages:
        html = (WEB / page).read_text(encoding="utf-8")
        assert '<html lang="zh-CN" data-theme="green">' in html
        theme = html.index('<script src="/theme.js" blocking="render"></script>')
        assert theme < html.index('<link rel="stylesheet"')
        assert theme < html.index('<script src="/common.js" defer>')
        assert 'class="route-loading" role="status"' in html
        assert 'id="app-sidebar" class="console-sidebar"' in html
        assert 'id="app-drawer" class="console-drawer"' in html
        assert 'id="sidebar-toggle"' in html
        assert 'id="drawer-open"' in html
