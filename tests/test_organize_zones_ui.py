import subprocess
from pathlib import Path


WEB = Path(__file__).resolve().parents[1] / "src" / "main" / "resources" / "stowling-web"


def test_organize_zone_task_scope_and_receivers() -> None:
    html = (WEB / "tasks.html").read_text(encoding="utf-8")
    assert 'src="/organize-zones-ui.js"' in html
    for field in ["scope", "targets", "overflow", "empty"]:
        assert html.count(f'id="organize-{field}"') == 1
    script = """
const assert = require("node:assert/strict");
require(process.argv[1]);
const {isTask, parameters} = globalThis.StowlingOrganizeZonesModel;
assert.ok(isTask({steps: [{moduleId: "ORGANIZE_CATEGORY_ZONES"}]}));
assert.ok(!isTask({steps: [{moduleId: "REFRESH_CONTAINER_CACHE"}]}));
assert.deepEqual(parameters(true, ["folder:a"]), {allZones: "true"});
assert.deepEqual(parameters(false, ["folder:a", "category-zone:b", "folder:a"], "region:x", "warehouse:y"),
    {targetRefs: JSON.stringify(["folder:a", "category-zone:b"]), overflowRef: "region:x", emptyBoxRef: "warehouse:y"});
assert.throws(() => parameters(false, []));
assert.throws(() => parameters(true, [], "region:x", "region:x"));
"""
    subprocess.run(["node", "-e", script, str(WEB / "organize-zones-ui.js")], check=True)
