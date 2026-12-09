import json
import shutil
import subprocess
from pathlib import Path
from typing import Any

import pytest


WEB = Path(__file__).resolve().parents[1] / "src/main/resources/stowling-web"
NODE = shutil.which("node")
pytestmark = pytest.mark.skipif(NODE is None, reason="Node.js is required")
RUNNER = r"""
const fs = require("node:fs");
const vm = require("node:vm");
class Element {
    /** @param {string} tag */
    constructor(tag) {
        this.tagName = tag.toUpperCase();
        this.children = [];
        this.listeners = {};
        this.attributes = {};
        this.dataset = {};
        this.classList = {
            /** @returns {void} */
            add() {}
        };
        this.disabled = false;
        this.checked = false;
        this.value = "";
    }
    /** @param {...Element} nodes @returns {void} */
    append(...nodes) {
        for (const node of nodes) {
            node.parentElement = this;
            this.children.push(node);
        }
    }
    /** @param {string} key @param {string} value @returns {void} */
    setAttribute(key, value) { this.attributes[key] = value; }
    /** @param {string} type @param {Function} callback @returns {void} */
    addEventListener(type, callback) { this.listeners[type] = callback; }
    /** @param {string} type @returns {void} */
    emit(type) {
        this.listeners[type]?.({target: this, /** @returns {void} */ preventDefault() {}});
    }
    /** @param {string} selector @returns {Array<Element>} */
    querySelectorAll(selector) {
        const tags = selector.split(",").map(value => value.trim().toUpperCase());
        return this.children.flatMap(child => [child, ...child.querySelectorAll(selector)])
            .filter(child => tags.includes(child.tagName));
    }
}
const events = [];
globalThis.Event = class {
    /** @param {string} type */
    constructor(type) { this.type = type; }
};
globalThis.CustomEvent = class {
    /** @param {string} type @param {object} [options] */
    constructor(type, options) { this.type = type; this.detail = options?.detail; }
};
globalThis.document = {
    listeners: {},
    activeElement: null,
    body: {},
    /** @param {string} type @param {Function} callback @returns {void} */
    addEventListener(type, callback) {this.listeners[type] = callback;},
    /** @param {Event} event @returns {void} */
    dispatchEvent(event) {events.push(event.type);},
};
globalThis.window = {Stowling: {
    /** @param {string} tag @param {string} className @param {string} text @returns {Element} */
    element(tag, className, text) {
        const node = new Element(tag);
        node.textContent = text;
        return node;
    }
}};
vm.runInThisContext(fs.readFileSync(process.argv[1], "utf8"));
const settings = window.StowlingSettings;
const endpoint = "/v1/auto-classify-tasks";
const rows = new Map();
let state;
let requests = [];
let responseItem;
let failRequest = false;
let renders = 0;
const Stowling = {
    /** @param {string} url @param {object} options @returns {Promise<object>} */
    async request(url, options) {
        requests.push({url, ...options});
        if (failRequest) throw new Error("offline");
        return {revision: "next", item: responseItem};
    },
    /** @returns {void} */
    showToast() {},
    /** @returns {void} */
    handleError() {},
};
/** @returns {boolean} */
function locked() {return state.busy || state.loading || state.saving || state.switching || !state.ready;}
/** @returns {void} */
function updateControls() {renders++;}
/** @returns {void} */
function renderList() {renders++;}
const source = fs.readFileSync(process.argv[2], "utf8");
const start = source.indexOf("async function setListening(");
const end = source.indexOf("\n    }", start) + 6;
const setListening = eval("(" + source.slice(start, end) + ")");
Promise.resolve(eval(process.argv[3])).then(result => process.stdout.write(JSON.stringify(result)));
"""


def run_ui(expression: str) -> Any:
    if NODE is None:
        raise RuntimeError("Node.js is unavailable")
    completed = subprocess.run(
        [NODE, "-e", RUNNER, str(WEB / "settings-ui.js"),
         str(WEB / "auto-classify-ui.js"), expression],
        check=True,
        capture_output=True,
        encoding="utf-8",
    )
    return json.loads(completed.stdout)


def test_reveal_uses_template_timing_and_cancels_stale_closing_animation() -> None:
    result = run_ui("""(async () => {
        const animations = [];
        window.getComputedStyle = () => ({opacity:'0.4'});
        const body = new Element('div');
        body.style = {};
        body.scrollHeight = 200;
        body.getBoundingClientRect = () => ({height:80});
        body.animate = (frames, options) => {
            let finish;
            let cancel;
            const finished = new Promise((resolve, reject) => {finish=resolve; cancel=reject;});
            const animation = {frames, options, finished, finish, cancel};
            animations.push(animation);
            return animation;
        };
        await settings.reveal(body, true);
        const initial = animations.length;
        const closing = settings.reveal(body, false);
        const closingInert = body.inert;
        const opening = settings.reveal(body, true);
        await closing;
        const beforeFinish = {hidden:body.hidden, inert:body.inert};
        animations[1].finish();
        await opening;
        return {initial, closingInert, beforeFinish, hidden:body.hidden,
            overflow:body.style.overflow, durations:animations.map(a=>a.options.duration),
            easing:animations[1].options.easing, opacity:animations[1].frames[0].opacity};
    })()""")

    assert result == {
        "initial": 0,
        "closingInert": True,
        "beforeFinish": {"hidden": False, "inert": False},
        "hidden": False,
        "overflow": "",
        "durations": [150, 200],
        "easing": "ease-out",
        "opacity": "0.4",
    }


def test_reveal_respects_reduced_motion_and_makes_closed_content_inert() -> None:
    result = run_ui("""(async () => {
        window.matchMedia = () => ({matches:true});
        const body = new Element('div');
        body.style = {};
        body.animate = () => {throw new Error('Animation must be skipped');};
        await settings.reveal(body, true);
        await settings.reveal(body, false);
        const closed = {hidden:body.hidden, inert:body.inert};
        await settings.reveal(body, true);
        return {closed, open:{hidden:body.hidden, inert:body.inert}};
    })()""")

    assert result == {
        "closed": {"hidden": True, "inert": True},
        "open": {"hidden": False, "inert": False},
    }


def test_optional_settings_preserve_values_and_preexisting_disabled_controls() -> None:
    result = run_ui(
        """(() => {
            const toggle = new Element('input');
            const content = new Element('div');
            const coordinate = new Element('input');
            coordinate.value = '34';
            const unavailable = new Element('select');
            unavailable.disabled = true;
            content.append(coordinate, unavailable);
            const section = settings.optionalSection('站位', '操作区域', toggle, content);
            const initial = {hidden: content.hidden, disabled: coordinate.disabled};
            toggle.checked = true;
            toggle.emit('change');
            const enabled = {hidden: content.hidden, disabled: coordinate.disabled,
                unavailable: unavailable.disabled};
            const header = section.root.children[0].children[0];
            header.emit('click');
            const folded = {hidden: content.hidden, disabled: coordinate.disabled};
            toggle.checked = false;
            toggle.emit('change');
            toggle.checked = true;
            toggle.emit('change');
            return {initial, enabled, folded, value: coordinate.value,
                unavailable: unavailable.disabled, type: header.type};
        })()"""
    )

    assert result["initial"] == {"hidden": True, "disabled": True}
    assert result["enabled"] == {"hidden": False, "disabled": False, "unavailable": True}
    assert result["folded"] == {"hidden": True, "disabled": False}
    assert result["value"] == "34"
    assert result["unavailable"] is True
    assert result["type"] == "button"


def test_invalid_fields_reveal_their_collapsed_configuration() -> None:
    result = run_ui(
        """(() => {
            const content = new Element('div');
            const control = new Element('input');
            content.append(control);
            const section = settings.disclosure('识别区', '坐标', content);
            document.listeners.invalid({target: control});
            return {open: section.root.open, role: section.root.tagName};
        })()"""
    )

    assert result == {"open": True, "role": "DETAILS"}


def test_invalid_optional_fields_reopen_the_enabled_feature() -> None:
    result = run_ui(
        """(() => {
            const toggle = new Element('input');
            toggle.checked = true;
            const content = new Element('div');
            settings.optionalSection('站位', '操作区域', toggle, content);
            const before = content.hidden;
            content.emit('invalid');
            return {before, after: content.hidden};
        })()"""
    )

    assert result == {"before": True, "after": False}


@pytest.mark.parametrize("enabled,operation", [(True, "start"), (False, "stop")])
def test_task_switch_updates_listening_without_replacing_another_unsaved_draft(
    enabled: bool, operation: str
) -> None:
    result = run_ui(
        f"""(async () => {{
            state = {{ready: true, busy: false, loading: false, saving: false, switching: false,
                revision: 'old', draftRevision: 'old', classificationRuns: [],
                items: [{{id: 'task-1', enabled: {str(not enabled).lower()}}}],
                draft: {{id: 'other-task', name: 'Unsaved name'}}, dirty: true}};
            rows.set('task-1', {{listening: new Element('input')}});
            responseItem = {{id: 'task-1', enabled: {str(enabled).lower()}}};
            await setListening('task-1', {str(enabled).lower()});
            return {{state, requests, renders, events}};
        }})()"""
    )

    assert result["requests"][0]["url"] == f"/v1/auto-classify-tasks/task-1/{operation}"
    assert json.loads(result["requests"][0]["body"]) == {"revision": "old"}
    assert result["state"]["items"][0]["enabled"] is enabled
    assert result["state"]["draft"] == {"id": "other-task", "name": "Unsaved name"}
    assert result["state"]["dirty"] is True
    assert result["state"]["switching"] is False
    assert result["renders"] >= 2
    assert result["events"] == ["stowling:task-switch-changed"]


def test_failed_task_switch_preserves_saved_state_and_reenables_controls() -> None:
    result = run_ui(
        """(async () => {
            state = {ready: true, busy: false, loading: false, saving: false, switching: false,
                revision: 'old', draftRevision: 'old', classificationRuns: [],
                items: [{id: 'task-1', enabled: false}], draft: {id: 'task-1', enabled: false}};
            rows.set('task-1', {listening: new Element('input')});
            failRequest = true;
            await setListening('task-1', true);
            return {state, renders, events};
        })()"""
    )

    assert result["state"]["items"][0]["enabled"] is False
    assert result["state"]["draft"]["enabled"] is False
    assert result["state"]["revision"] == "old"
    assert result["state"]["switching"] is False
    assert result["renders"] >= 2
    assert result["events"] == ["stowling:monitor-refresh"]


def test_delayed_native_toggle_does_not_reopen_a_module_after_user_closes_it() -> None:
    result = run_ui(
        """(async () => {
            const body = new Element('div');
            const section = settings.disclosure('识别区', '坐标', body);
            section.summary.emit('click');
            section.summary.emit('click');
            section.root.emit('toggle');
            await Promise.resolve();
            const closed = {open:section.root.open, hidden:body.hidden,
                expanded:section.summary.attributes['aria-expanded']};
            section.root.open = true;
            section.root.emit('toggle');
            return {closed, external:{open:section.root.open, hidden:body.hidden}};
        })()"""
    )
    assert result == {
        "closed": {"open": False, "hidden": True, "expanded": "false"},
        "external": {"open": True, "hidden": False},
    }


def test_reveal_skips_animation_inside_hidden_ancestor_or_zero_height_change() -> None:
    result = run_ui("""(async () => {
        const animations = [];
        const cardBody = new Element('div');
        cardBody.hidden = true;
        cardBody.closest = (selector) => selector === '[hidden]' && cardBody.hidden ? cardBody : null;
        const inner = new Element('div');
        inner.style = {};
        inner.scrollHeight = 0;
        inner.getBoundingClientRect = () => ({height: 0});
        inner.closest = (selector) => cardBody.closest(selector);
        inner.animate = (frames, options) => {
            animations.push({frames, options});
            return {finished: Promise.resolve(), cancel() {}};
        };
        cardBody.append(inner);

        await settings.reveal(inner, false);
        await settings.reveal(inner, true);
        const insideHidden = {hidden: inner.hidden, inert: inner.inert, animations: animations.length};

        cardBody.hidden = false;
        await settings.reveal(inner, false);
        await settings.reveal(inner, true);
        const zeroHeight = {hidden: inner.hidden, animations: animations.length};

        inner.scrollHeight = 160;
        await settings.reveal(inner, false, {instant: true});
        await settings.reveal(inner, true, {instant: true});
        const instantOpt = {hidden: inner.hidden, animations: animations.length};

        await settings.reveal(inner, false);
        await settings.reveal(inner, true);
        return {insideHidden, zeroHeight, instantOpt, visibleAnimations: animations.length};
    })()""")

    assert result == {
        "insideHidden": {"hidden": False, "inert": False, "animations": 0},
        "zeroHeight": {"hidden": False, "animations": 0},
        "instantOpt": {"hidden": False, "animations": 0},
        "visibleAnimations": 1,
    }


def test_auto_classify_reveals_phase_sections_before_card_body() -> None:
    source = (WEB / "auto-classify-ui.js").read_text("utf-8")
    update_fn = source.split("function updateControls()", 1)[1].split("function selectTask(", 1)[0]
    phase_idx = update_fn.index("window.StowlingSettings.reveal(body, expanded")
    select_idx = update_fn.index("selectView?.refresh(true);")
    row_idx = update_fn.index("window.StowlingSettings.reveal(row.body, expanded);")
    assert phase_idx < select_idx < row_idx
