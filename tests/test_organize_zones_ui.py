import subprocess
from pathlib import Path


WEB = Path(__file__).resolve().parents[1] / "src" / "main" / "resources" / "stowling-web"


def test_organize_zone_task_scope_and_receivers() -> None:
    html = (WEB / "tasks.html").read_text(encoding="utf-8")
    assert 'src="/organize-zones-ui.js"' in html
    for field in ["scope", "targets", "mode", "overflow", "empty"]:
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
assert.throws(() => parameters(false, []));
assert.throws(() => parameters(true, [], "region:x", "region:x"));
"""
    subprocess.run(["node", "-e", script, str(WEB / "organize-zones-ui.js")], check=True)
