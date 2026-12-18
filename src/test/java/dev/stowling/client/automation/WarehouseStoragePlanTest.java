package dev.stowling.client.automation;

import static dev.stowling.client.automation.WarehouseDepositQuery.Form.*;
import static dev.stowling.client.automation.WarehouseStoragePlan.Kind.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.client.automation.WarehouseDepositQuery.Load;
import dev.stowling.client.automation.WarehouseStoragePlan.Request;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.runtime.modules.WarehouseStock;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class WarehouseStoragePlanTest {
    private final StoragePolicy policy = new StoragePolicy(StorageMode.MIXED, 50, true,
            null, false, 27, null, false, "fixed-loose");
    private final ContainerTarget first = new ContainerTarget(new BlockPosition(1, 2, 3), "chest", null, policy);
    private final ContainerTarget second = new ContainerTarget(new BlockPosition(4, 2, 3), "chest", null, policy);
    private final Load rails = new Load(FULL_BOX, "minecraft:rail", 64, false, false);
    private final Load loose = new Load(LOOSE, "minecraft:rail", 64, false, false);

    @BeforeAll static void init() { MinecraftTestBootstrap.initialize(); }

    private static ItemStack box(int stacks) {
        var box = new ItemStack(Items.SHULKER_BOX);
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(
                Collections.nCopies(stacks, new ItemStack(Items.RAIL, 64))));
        return box;
    }

    private final WarehouseStock ledger = new WarehouseStock();
    private final WarehouseStoragePlan planner = new WarehouseStoragePlan(
            new WarehouseDepositQuery(ledger), ref -> List.of(second));

    @Test void twoShipmentsCannotClaimTheLastSlotTwice() {
        ledger.observe(first, CacheSnapshot.from(1, List.of()));
        ledger.observe(second, CacheSnapshot.from(1, List.of()));
        var stone = new Load(LOOSE, "minecraft:stone", 64, false, false);
        var targets = List.of(first, first, second);
        var orders = List.of(new Request("rails", loose, 64, targets), new Request("stone", stone, 1, targets));
        var a = planner.plan(orders);
        assertEquals(first, a.get("rails").first().target());
        assertEquals(second, a.get("stone").first().target());
        assertEquals(a, planner.plan(orders));
    }

    @Test void allocatesLooseThenReceiverThenNewShellAndRechecksOnChange() {
        ledger.observe(first, CacheSnapshot.from(54, List.of(box(26))));
        var orders = List.of(new Request("rails", loose, 28 * 64 + 1, List.of(first)));
        var a = planner.plan(orders).get("rails");
        assertEquals(List.of(STORE, MERGE, PACK), a.steps().stream().map(WarehouseStoragePlan.Step::kind).toList());
        assertEquals(1, a.shells());
        assertEquals(64, a.steps().get(1).units());
        ledger.recheck(first);
        assertEquals(CHECK, planner.plan(orders).get("rails").first().kind());
    }

    @Test void externalReceiverRequiresConfirmationAndReturnsFullToFormalStorage() {
        var policy = new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null, false, null,
                "region:12345678-1234-1234-1234-123456789abc");
        var formal = first.withStandingArea(null, policy);
        var orders = List.of(new Request("rails", loose, 64, List.of(formal)));
        ledger.observe(formal, CacheSnapshot.from(27, List.of()));
        assertEquals(second, planner.plan(orders).get("rails").first().target());
        ledger.observe(second, CacheSnapshot.from(27, List.of(box(26))));
        var step = planner.plan(orders).get("rails").first();
        assertEquals(MERGE, step.kind());
        assertEquals(formal, step.target());
        assertEquals(second, step.pickup());
    }

    @Test void swapsBeforeSplittingAndNeverUsesReservedBoxSpaceTwice() {
        ledger.observe(first, CacheSnapshot.from(54, Collections.nCopies(27, box(26))));
        var orders = List.of(new Request("box", rails, 27 * 64, List.of(first)));
        assertEquals(SWAP, planner.plan(orders).get("box").first().kind());
        ledger.observe(first, CacheSnapshot.from(54, Collections.nCopies(27, box(27))));
        assertEquals(UNPACK, planner.plan(orders).get("box").first().kind());
    }
}
