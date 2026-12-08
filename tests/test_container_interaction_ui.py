from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "src" / "main" / "resources" / "stowling-web"


def read(name: str) -> str:
    return (WEB / name).read_text(encoding="utf-8")


def function_source(source: str, name: str) -> str:
    body = source.split(f"function {name}(", 1)[1]
    return body.split("\n    /**", 1)[0]


def test_editor_uses_single_container_and_counted_operations() -> None:
    source = read("v2-task-editor.js")
    assert "Model.interactionParameters(step.parameters.operation)" in function_source(source, "actionEditor")
    assert "Model.INTERACTION_OPERATIONS" in function_source(source, "interactionOperationSelect")
    assert '? ["coordinate", "output"]' in function_source(source, "referenceTypesFor")
    assert '{ operation: "OPEN", targetRef: "" }' in function_source(source, "moduleSelect")
    assert 'Model.isInteractionStep(step, "COLLECT")' not in source
    assert 'Model.isInteractionStep(step, "FIND")' not in source
