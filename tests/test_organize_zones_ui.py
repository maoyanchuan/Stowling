import subprocess
from pathlib import Path


WEB = Path(__file__).resolve().parents[1] / "src" / "main" / "resources" / "stowling-web"


def test_organize_zone_task_scope_and_receivers() -> None:
    html = (WEB / "tasks.html").read_text(encoding="utf-8")
    assert 'src="/organize-zones-ui.js"' in html
    for field in ["scope", "targets", "mode", "overflow", "empty", "borrow-empty"]:
        assert html.count(f'id="organize-{field}"') == 1
    script = """
const assert = require("node:assert/strict");
require(process.argv[1]);
const {isTask, parameters, modeFor} = globalThis.StowlingOrganizeZonesModel;
assert.ok(isTask({steps: [{moduleId: "ORGANIZE_CATEGORY_ZONES"}]}));
assert.ok(!isTask({steps: [{moduleId: "REFRESH_CONTAINER_CACHE"}]}));
assert.equal(modeFor(null), "cached");
assert.equal(modeFor({steps: [{parameters: {allZones: "true"}}]}), "all");
for (const mode of ["all", "cached"]) {
    const params = parameters(true, ["folder:a"], "", "", mode);
    assert.deepEqual(params, {allZones: "true", cachedOnly: String(mode === "cached")});
    assert.equal(modeFor({steps: [{parameters: params}]}), mode);
}
assert.deepEqual(parameters(false, ["folder:a", "category-zone:b", "folder:a"], "region:x", "warehouse:y"),
    {targetRefs: JSON.stringify(["folder:a", "category-zone:b"]), cachedOnly: "true", overflowRef: "region:x", emptyBoxRef: "warehouse:y"});
assert.deepEqual(parameters(true, [], "region:x", "warehouse:y", "cached", true),
    {allZones: "true", cachedOnly: "true", overflowRef: "region:x", emptyBoxRef: "warehouse:y", allowBorrowEmptyBoxes: "true"});
assert.deepEqual(parameters(true, [], "region:x", "", "cached", true),
    {allZones: "true", cachedOnly: "true", overflowRef: "region:x"});
assert.throws(() => parameters(false, []));
assert.throws(() => parameters(true, [], "region:x", "region:x"));
"""
    subprocess.run(["node", "-e", script, str(WEB / "organize-zones-ui.js")], check=True)


def test_organize_zone_uses_3_step_flow_with_inline_recent_records() -> None:
    import re
    import pytest

    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        browser = None
        for channel in (None, "msedge", "chrome"):
            try:
                browser = runtime.chromium.launch(**({"channel": channel} if channel else {}))
                break
            except playwright.Error:
                continue
        if browser is None:
            pytest.skip("Playwright Chromium is required")
        page = browser.new_page(viewport={"width": 1200, "height": 900})
        html = (WEB / "tasks.html").read_text(encoding="utf-8")
        html = re.sub(r"<script\b[^>]*>[\s\S]*?</script>", "", html)
        page.set_content(re.sub(r"<link\b[^>]*>", "", html))
        for name in ("styles.css", "workbench.css", "pickup-task-settings.css"):
            page.add_style_tag(content=(WEB / name).read_text(encoding="utf-8"))
        page.add_script_tag(content=r"""
            window.backend = {
                revision: '1', handlers: [],
                tasks: [{
                    id: 'org/1', name: '整理主仓',
                    steps: [{id: 's1', moduleId: 'ORGANIZE_CATEGORY_ZONES',
                        parameters: {allZones: 'true', cachedOnly: 'true'}}]
                }]
            };
            window.Stowling = {
                element(tag, css = '', text = '') {
                    const el = document.createElement(tag);
                    el.className = css;
                    el.textContent = text;
                    return el;
                },
                isConnected: () => true,
                canViewTask: () => true,
                canEditTask: () => true,
                canRunTask: () => true,
                canManageRuntime: () => true,
                showToast() {},
                handleError() {},
                onConnected(fn) { backend.handlers.push(fn); },
                async request(path, options = {}) {
                    const method = options.method || 'GET';
                    if (path === '/v1/coordinate-resources') {
                        return {
                            coordinates: [{id: 'c1', name: '空盒箱'}],
                            regions: [{id: 'r1', name: '总溢出区'}],
                            categoryZones: [{id: 'z1', name: '建材区'}],
                            catalog: {folders: [], placements: {}, warehouses: []}
                        };
                    }
                    if (method === 'PUT') {
                        const body = JSON.parse(options.body);
                        backend.tasks[0].steps = body.steps;
                        backend.revision = String(Number(backend.revision) + 1);
                    }
                    return structuredClone({revision: backend.revision, tasks: backend.tasks, taskId: 'org/1'});
                }
            };
        """)
        for name in ("resource-picker.js", "settings-ui.js", "task-select-ui.js",
                     "task-autosave.js", "organize-zones-ui.js"):
            page.add_script_tag(content=(WEB / name).read_text(encoding="utf-8"))
        stage_script = (WEB / "tasks.js").read_text(encoding="utf-8").split(
            "/* === Scheme D4: Unified Fixed-Height Hero Stage Controller === */", 1
        )[1]
        page.add_script_tag(content=stage_script)
        page.evaluate("async () => { for (const fn of backend.handlers) await fn(); }")
        page.locator("#organize-zones-list .pickup-task-expand").click()
        assert page.locator("#organize-flow-section").is_visible()
        assert page.locator("#hero-other-recent").is_hidden()
        assert page.locator("#organize-recent-records").is_visible()
        assert page.locator("#organize-flow-canvas .classify-node-name").all_inner_texts() == [
            "整理范围", "整理方式", "溢出与空盒"
        ]
        assert page.locator('#organize-flow-canvas [data-flow-step="scope"]').get_attribute("data-state") == "active"
        assert page.locator('#organize-flow-canvas [data-flow-step="mode"]').get_attribute("data-state") == "default"
        assert page.locator('#organize-flow-canvas [data-flow-step="extra"]').get_attribute("data-state") == "skip"
        page.locator("#organize-flow-hide-skipped").click()
        assert page.locator("#organize-flow-canvas .classify-flow-node").count() == 2
        page.locator("#organize-flow-hide-skipped").click()
        assert page.locator("#organize-flow-canvas .classify-flow-node").count() == 3
        page.locator('#organize-flow-canvas [data-flow-step="extra"]').click()
        page.locator("#organize-overflow + .task-select-trigger").click()
        page.locator(".coord-inline-drawer:not([hidden])").get_by_role("option", name="总溢出区").click()
        page.wait_for_function("backend.tasks[0].steps[0].parameters.overflowRef === 'region:r1'")
        assert page.locator('#organize-flow-canvas [data-flow-step="extra"]').get_attribute("data-state") == "active"
        page.locator("#organize-flow-stage [data-flow-reset]").click()
        page.wait_for_function("!backend.tasks[0].steps[0].parameters.overflowRef")
        assert page.locator('#organize-flow-canvas [data-flow-step="extra"]').get_attribute("data-state") == "skip"
        assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")
        browser.close()
