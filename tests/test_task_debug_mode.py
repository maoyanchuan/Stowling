import json
import shutil
import subprocess
from pathlib import Path
from typing import Any

import pytest


ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "src/main/resources/stowling-web"
NODE = shutil.which("node")
RUNNER = r"""
const fs = require("node:fs");
const vm = require("node:vm");
const [file, initial, unavailable, storageKey = ""] = process.argv.slice(1);
const key = storageKey || "stowling.taskDebugMode";
const stored = new Map(initial === "absent" ? [] : [[key, initial]]);
if (storageKey) stored.set("stowling.taskDebugMode", "true");
const events = [];
const toggle = {checked: false, dataset: storageKey ? {storageKey} : {}, listeners: {},
    /** @param {string} type @param {Function} callback @returns {void} */
    addEventListener(type, callback) { this.listeners[type] = callback; }};
globalThis.window = {localStorage: {
    /** @param {string} key @returns {string | null} */
    getItem(key) { if (unavailable === "true") throw Error("blocked");
        return stored.get(key) ?? null; },
    /** @param {string} key @param {string} value @returns {void} */
    setItem(key, value) { if (unavailable === "true") throw Error("blocked");
        stored.set(key, value); }
}};
globalThis.document = {
    /** @returns {object} */
    querySelector() { return toggle; },
    /** @param {object} event @returns {void} */
    dispatchEvent(event) { events.push(event.type); }
};
globalThis.CustomEvent = class {
    /** @param {string} type */
    constructor(type) { this.type = type; }
};
vm.runInThisContext(fs.readFileSync(file, "utf8"));
const states = [window.StowlingTaskDebugMode.enabled()];
for (const enabled of [true, false, true]) {
    toggle.checked = enabled;
    toggle.listeners.change();
    states.push(window.StowlingTaskDebugMode.enabled());
}
process.stdout.write(JSON.stringify({states, events,
    stored: stored.get(key), taskStored: stored.get("stowling.taskDebugMode")}));
"""


@pytest.mark.skipif(NODE is None, reason="Node.js is required")
@pytest.mark.parametrize("initial,expected", [("absent", False), ("false", False),
                                             ("true", True), ("invalid", False)])
@pytest.mark.parametrize("unavailable", [False, True])
def test_debug_mode_defaults_off_and_survives_storage_failure(
    initial: str, expected: bool, unavailable: bool,
) -> None:
    completed = subprocess.run(
        [NODE, "-e", RUNNER, str(WEB / "task-debug-mode.js"), initial,
         str(unavailable).lower()], check=True, capture_output=True, encoding="utf-8",
    )
    result: dict[str, Any] = json.loads(completed.stdout)
    assert result["states"] == [False if unavailable else expected, True, False, True]
    assert result["events"] == ["stowling:task-debug-mode-changed"] * 3
    if not unavailable:
        assert result["stored"] == "true"


@pytest.mark.skipif(NODE is None, reason="Node.js is required")
def test_coordinate_experimental_mode_uses_independent_storage_key() -> None:
    completed = subprocess.run(
        [NODE, "-e", RUNNER, str(WEB / "task-debug-mode.js"), "absent", "false",
         "stowling.coordinateExperimentalMode"],
        check=True, capture_output=True, encoding="utf-8",
    )
    result: dict[str, Any] = json.loads(completed.stdout)
    assert result["states"] == [False, True, False, True]
    assert result["stored"] == "true"
    assert result["taskStored"] == "true"


