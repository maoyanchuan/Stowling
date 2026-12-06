from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
PORT = (
    ROOT
    / "src/main/java/dev/stowling/client/automation/"
    / "MinecraftContainerTransferPort.java"
)


def port_source() -> str:
    return PORT.read_text(encoding="utf-8")


def method_source(source: str, start: str, end: str) -> str:
    return source.split(start, 1)[1].split(end, 1)[0]


def test_capacity_blocked_requested_stacks_end_attempt_successfully() -> None:
    ready = method_source(
        port_source(),
        "private ContainerTransferResult pollReady() {",
        "private ContainerTransferResult pollConfirmation() {",
    )

    candidate_missing = ready.split("if (candidate == null) {", 1)[1]
    assert "if (hasRequestedStack(menu, active.remaining)) {" in candidate_missing
    assert 'return succeed("当前容器容量不足，仍有物品待存入");' in candidate_missing
    assert 'return fail("当前容器没有可安全转移的物品");' in candidate_missing
    assert candidate_missing.index("hasRequestedStack") < candidate_missing.index(
        'return fail("当前容器没有可安全转移的物品");'
    )


def test_food_and_storage_tasks_share_the_container_open_interaction() -> None:
    # Shulker placement is the other intentional block interaction.
    automation = PORT.parent
    calls = {
        path.stem for path in automation.glob("*.java")
        if ".useItemOn(" in path.read_text(encoding="utf-8")
    }
    assert calls == {"MinecraftContainerVisit", "MinecraftShulkerAction"}
    modules = ROOT / "src/main/java/dev/stowling/v2/runtime/modules"
    request = (modules / "WithdrawFoodModule.java").read_text(encoding="utf-8")
    assert "new WarehouseAccess(context, target).withdrawUpTo(request" in request
    container = (automation / "MinecraftContainerModule.java").read_text(encoding="utf-8")
    counted = method_source(container, "StorageRequest withdrawUpTo(", "MinecraftStorageSession storageSession()")
    assert "new MinecraftStorageAccess(" in counted


def test_requested_quantities_and_pickup_retention_keep_separate_policies() -> None:
    source = port_source()
    assert "active.keepOpen ? stack.getCount() : remaining.getOrDefault(key, 0)" in source
    assert "DepositTransferPlan.create(" in source
    assert "MinecraftContainerInteractions.capacity(slot, stack)" in source
    assert "if (active.keepOpen) retainedVisit = active.visit;" in source
    assert "return end(ContainerTransferState.FAILED, message);" in source
