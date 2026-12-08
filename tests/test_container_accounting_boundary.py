from pathlib import Path


AUTOMATION = Path(__file__).resolve().parents[1] / "src/main/java/dev/stowling/client/automation"


def test_single_container_interaction_has_no_warehouse_or_inventory_bookkeeping():
    for name in ("MinecraftContainerModule.java", "MinecraftStorageAccess.java"):
        source = (AUTOMATION / name).read_text(encoding="utf-8")
        for business_call in ("WarehouseAccess", "WarehouseDepositRange", ".warehouse()",
                              ".recordWithdrawn(", ".consumeDeposit(", ".recordDelivery("):
            assert business_call not in source, f"{name} depends on {business_call}"
