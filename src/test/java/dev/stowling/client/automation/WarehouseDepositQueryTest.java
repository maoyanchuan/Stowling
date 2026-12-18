package dev.stowling.client.automation;

import static dev.stowling.client.automation.WarehouseDepositQuery.Form.*;
import static dev.stowling.client.automation.WarehouseDepositQuery.Status.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.client.automation.WarehouseDepositQuery.Load;
import dev.stowling.client.automation.WarehouseDepositQuery.PackingEstimate;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.runtime.modules.WarehouseStock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class WarehouseDepositQueryTest {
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

    @Test void historyCanSuggestPackingButCannotConfirmCapacityOrSurviveInvalidation() {
        var previous = CacheSnapshot.from(54, List.of(box(26)));
        var stock = new WarehouseStock(ContainerTarget::physicalPosition, ignored -> Optional.of(previous));
        var query = new WarehouseDepositQuery(stock);
        var boxed = new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null);
        assertEquals(Optional.of(new PackingEstimate(0, 64, 2, false, false)),
                query.estimate(first, boxed, loose, 64 + 27 * 64 + 1));
        assertEquals(UNKNOWN, query.query(first, boxed, loose));
        assertEquals(Optional.empty(), stock.capacity(first));
        stock.observe(first, CacheSnapshot.from(27, List.of()));
        assertEquals(Optional.of(new PackingEstimate(0, 0, 1, false, true)),
                query.estimate(first, boxed, loose, 64));
        stock.recheck(first);
        assertEquals(Optional.empty(), query.estimate(first, boxed, loose, 64));
        stock.forget(first);
        assertEquals(Optional.empty(), query.estimate(first, boxed, loose, 64));
    }

    @Test void budgetsLooseQuotaAndHalfBoxesBeforeSuggestingNewBoxes() {
        var stock = new WarehouseStock();
        var query = new WarehouseDepositQuery(stock);
        var slots = new ArrayList<>(Collections.nCopies(27, new ItemStack(Items.RAIL, 64)));
        slots.set(0, new ItemStack(Items.RAIL, 61));
        slots.add(box(26));
        stock.observe(first, CacheSnapshot.from(54, slots));
        assertEquals(Optional.of(new PackingEstimate(3, 64, 1, false, true)),
                query.estimate(first, policy, loose, 68));
        var external = new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null, false, null,
                "region:12345678-1234-1234-1234-123456789abc");
        assertEquals(Optional.of(new PackingEstimate(0, 64, 0, true, true)),
                query.estimate(first, external, loose, 65));
        stock.observeCapacity(first, 54, 1);
        assertEquals(Optional.empty(), query.estimate(first, policy, loose, 68));
    }

    @Test void avoidsReservingTheLastSlotTwiceAndRespectsSmallStacks() {
        var stock = new WarehouseStock();
        var query = new WarehouseDepositQuery(stock);
        var mixed = new StoragePolicy(StorageMode.MIXED, 0, true, null, false, 1, null);
        var pearls = new Load(LOOSE, "minecraft:ender_pearl", 16, false, false);
        stock.observe(first, CacheSnapshot.from(1, List.of()));
        assertEquals(Optional.of(new PackingEstimate(16, 0, 0, false, true)),
                query.estimate(first, mixed, pearls, 17));
        stock.observe(first, CacheSnapshot.from(27, List.of(box(10))));
        assertEquals(Optional.of(new PackingEstimate(16, 0, 2, false, true)),
                query.estimate(first, mixed, pearls, 16 * 28 + 1));
    }

    @Test void checksAllTargetsUsingOnlyCurrentCompleteReads() {
        var full = CacheSnapshot.from(54, Collections.nCopies(27, box(27)));
        var stock = new WarehouseStock(ContainerTarget::physicalPosition, ignored -> Optional.of(full));
        stock.observe(first, full);
        var query = new WarehouseDepositQuery(stock);
        var range = List.of(first, second);
        assertEquals(UNKNOWN, query.query(range, rails));
        stock.observe(first, full);
        assertEquals(UNKNOWN, query.query(range, rails));
        stock.observe(second, CacheSnapshot.from(54, List.of()));
        assertEquals(AVAILABLE, query.query(range, rails));
        stock.observe(second, full);
        assertEquals(FULL, query.query(range, rails));
        assertEquals(AVAILABLE, query.query(range, new Load(LOOSE, rails.item(), 64, false, false)));
        assertEquals(UNKNOWN, new WarehouseDepositQuery(stock).query(range, rails));
        stock.begin(second, true).settle(Map.of(MinecraftItemIdentity.key(box(27)), 1));
        assertEquals(UNKNOWN, query.query(range, rails));
        stock.observe(second, CacheSnapshot.from(54, Collections.nCopies(26, box(27))));
        assertEquals(AVAILABLE, query.query(range, rails));
        stock.forget(second);
        assertEquals(UNKNOWN, query.query(range, rails));
    }

    @Test void distinguishesLooseSlackAndMatchingHalfFromSpaceForAnotherBox() {
        var stock = new WarehouseStock();
        var query = new WarehouseDepositQuery(stock);
        var slots = new ArrayList<>(Collections.nCopies(27, new ItemStack(Items.RAIL, 64)));
        slots.addAll(Collections.nCopies(27, box(27)));
        slots.set(0, new ItemStack(Items.RAIL, 63));
        stock.observe(first, CacheSnapshot.from(slots));
        assertEquals(FULL, query.query(List.of(first), rails));
        assertEquals(AVAILABLE, query.query(List.of(first), new Load(LOOSE, rails.item(), 64, false, false)));
        slots.set(53, box(26));
        stock.observe(first, CacheSnapshot.from(slots));
        assertEquals(AVAILABLE, query.query(List.of(first), rails));
        assertEquals(AVAILABLE, query.query(List.of(first), new Load(PARTIAL_BOX, rails.item(), 64, false, false)));
        assertEquals(FULL, query.query(List.of(first), new Load(FULL_BOX, "minecraft:powered_rail", 64, false, false)));
        assertEquals(FULL, query.query(List.of(first), new Load(SEALED_BOX, rails.item(), 64, false, false)));
    }
}
