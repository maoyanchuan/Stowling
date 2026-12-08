import json
import shutil
import subprocess
from pathlib import Path
from typing import Any

import pytest


ROOT = Path(__file__).resolve().parents[1]
MODEL = ROOT / "src" / "main" / "resources" / "stowling-web" / "v2-task-model.js"
NODE = shutil.which("node")
pytestmark = pytest.mark.skipif(
    NODE is None,
    reason="Node.js is required to exercise the JavaScript task model",
)

NODE_RUNNER = """
const fs = require("node:fs");
const vm = require("node:vm");
const source = fs.readFileSync(process.argv[1], "utf8");
globalThis.window = {
    Stowling: {
        clone(value) {
            return JSON.parse(JSON.stringify(value));
        },
    },
};
vm.runInThisContext(source, { filename: process.argv[1] });
const result = vm.runInThisContext(`(${process.argv[2]})`);
process.stdout.write(JSON.stringify(result));
"""


def _run_model(expression: str) -> Any:
    if NODE is None:
        raise RuntimeError("Node.js is unavailable")
    completed = subprocess.run(
        [NODE, "-e", NODE_RUNNER, str(MODEL), expression],
        check=True,
        capture_output=True,
        encoding="utf-8",
        text=True,
    )
    return json.loads(completed.stdout)


def test_container_operations_are_in_place_and_single_target() -> None:
    result = _run_model("""
        (() => {
            const m = window.StowlingTaskModel;
            const validate = (op, parameters) => m.validateInteractionStep(
                m.actionStep("CONTAINER_INTERACTION", {operation: op, ...parameters}));
            const target = {targetRef: "output:storage"};
            const transfer = {...target, itemId: "minecraft:stone", count: "64"};
            return {
                operations: m.INTERACTION_OPERATIONS,
                valid: [validate("OPEN", target), validate("DEPOSIT", transfer), validate("WITHDRAW", transfer)],
                invalid: [validate("FIND", target), validate("COLLECT", target), validate("READ", target),
                    validate("OPEN", transfer), validate("DEPOSIT", {...transfer, targetRef: "region:cache"}),
                    validate("WITHDRAW", {...transfer, count: "1e2"}), validate("DEPOSIT", {...transfer, count: "0"}),
                    validate("DEPOSIT", {...transfer, count: "2147483648"}), validate("WITHDRAW", target),
                    validate("OPEN", {targetRef: "output:unknown"}), validate("DEPOSIT", {...transfer, itemId: "?"})],
                newStep: m.newStep({id: "CONTAINER_INTERACTION", kind: "ACTION"}).parameters
            };
        })()
    """)
    assert result["operations"] == ["OPEN", "DEPOSIT", "WITHDRAW"]
    assert result["valid"] == [[], [], []]
    assert all(result["invalid"])
    assert result["newStep"] == {"operation": "OPEN", "targetRef": ""}
