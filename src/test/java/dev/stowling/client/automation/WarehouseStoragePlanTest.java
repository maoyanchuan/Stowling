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

    @Test void repeatedMaterialSharesOneLooseQuotaAcrossRequests() {
        var perItem = new StoragePolicy(StorageMode.PER_ITEM_MIXED, 0, true, null, false, 1, null);
        var target = first.withStandingArea(null, perItem);
        ledger.observe(target, CacheSnapshot.from(27, List.of(new ItemStack(Items.RAIL, 12))));
        var partial = new Load(PARTIAL_BOX, loose.item(), 64, true, false);
        var orders = List.of(new Request("loose", loose, 32, List.of(target)),
                new Request("partial", partial, 40, List.of(target)),
                new Request("extra", loose, 32, List.of(target)));
        var result = planner.plan(orders);
        assertEquals(32, result.get("loose").first().units());
        assertEquals(UNPACK, result.get("partial").first().kind());
        assertEquals(20, result.get("partial").first().units());
        assertEquals(PACK, result.get("extra").first().kind());
        assertEquals(result, planner.plan(orders));
        assertEquals(52, planner.deficit(List.of(target), loose.item(), 64));
    }

    @Test void oneReceiverBeatsTwoAndAnUpdatedReadReplacesTheChoice() {
        var boxed = first.withStandingArea(null, new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
        var orders = List.of(new Request("loose", loose, 76, List.of(boxed)));
        ledger.observe(boxed, CacheSnapshot.from(27, List.of(box(26), box(25))));
        var plan = planner.plan(orders).get("loose");
        assertEquals(1, plan.steps().size());
        assertEquals(MinecraftItemIdentity.key(box(25)), plan.first().receiver());
        ledger.observe(boxed, CacheSnapshot.from(27, List.of(box(26))));
        var updated = planner.plan(orders).get("loose");
        assertEquals(List.of(MERGE, PACK), updated.steps().stream().map(WarehouseStoragePlan.Step::kind).toList());
        assertEquals(1, updated.shells());
    }

    @Test void orderedStorageBudgetsMergedLooseStacksOnce() {
        var target = first.withStandingArea(null, new StoragePolicy(StorageMode.MIXED, 0, true,
                null, false, 1, null, false, "fixed-loose"));
        ledger.observe(target, CacheSnapshot.from(2, List.of(new ItemStack(Items.RAIL, 30),
                new ItemStack(Items.RAIL, 30))));
        var plan = planner.plan(List.of(new Request("a", loose, 5, List.of(target)))).get("a");
        assertEquals(4, plan.first().units());
        assertEquals(1, plan.shells());
    }
}
