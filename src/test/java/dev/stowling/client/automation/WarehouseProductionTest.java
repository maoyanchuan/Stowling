package dev.stowling.client.automation;

import dev.stowling.automation.CraftingRecipeSnapshot;
import dev.stowling.automation.CraftingRecipeSnapshot.*;
import dev.stowling.automation.WorkstationType;
import dev.stowling.client.automation.WarehouseStockOrder.*;
import dev.stowling.v2.runtime.modules.CraftingExecutionRequest;
import java.util.*;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static dev.stowling.client.automation.WarehouseStockOrderTest.*;
import static org.junit.jupiter.api.Assertions.*;

class WarehouseProductionTest {
    @BeforeAll static void setup() { MinecraftTestBootstrap.initialize(); }

    static CraftingRecipeSnapshot book() {
        var cells = new LinkedHashMap<Integer, Slot>();
        for (int i = 0; i < 9; i++) if (i != 4) cells.put(i, new Slot(Map.of(PLANK, Optional.empty())));
        return new CraftingRecipeSnapshot(1, List.of(
                new Recipe(Layout.SHAPED, 1, 1, Map.of(0, new Slot(Map.of(LOG, Optional.empty()))),
                        new Amount(PLANK, 4)),
                new Recipe(Layout.SHAPED, 3, 3, cells, new Amount(CHEST, 1))), List.of());
    }

    static WarehouseProduction.Policy policy(int batch) {
        return new WarehouseProduction.Policy(batch, 81, 81, List.of(RAW),
                Map.of(WorkstationType.CRAFTING_TABLE, new CraftingExecutionRequest.Station(
                        "world", STATION.position())), STATION, List.of(EXTRA), List.of(RETURNS));
    }

    private static World world(int logs, int slots) {
        var w = new World();
        var raw = box(Collections.nCopies(27, new ItemStack(Items.OAK_LOG, 64)).toArray(ItemStack[]::new));
        w.set(RAW, 27, Collections.nCopies(logs, raw).toArray(ItemStack[]::new));
        w.set(SHELLS, 3, box(), box(), box());
        w.set(DEST, slots);
        return w;
    }

    private static Goal production(int ceiling, int batch) {
        return new Goal(CHEST, 64, 1, ceiling, List.of(), List.of(DEST), policy(batch));
    }

    @Test void sixDonorsAndOneLoanProduceThreeBoxesInOneDelivery() {
        var w = world(6, 3);
        var result = w.run(w.order(production(FULL * 3, FULL * 3)), false);
        assertEquals(Outcome.COMPLETE, result.outcome());
        assertEquals(Map.of(CHEST, 5184L), result.produced());
        assertEquals(Map.of(CHEST, 5184), result.deliveredItems());
        assertEquals(Map.of(CHEST, 3), result.deliveredBoxes());
        assertTrue(result.multiLevel());
        assertTrue(result.quotaReached());
        assertEquals(2, result.reusedSourceBoxes());
        assertTrue(result.skipped().isEmpty());
        assertEquals(1, result.trips());
        assertEquals(1, Collections.frequency(w.opens, RAW));
        assertEquals(1, Collections.frequency(w.opens, SHELLS));
        assertEquals(2, w.live.get(SHELLS).occupiedSlots());
        assertEquals(7, w.placed);
        assertEquals(7, w.recovered);
        assertEquals(6, w.placedKeys.stream().filter(k -> !k.equals("minecraft:shulker_box")).count());
        assertEquals(1, w.deliveries.size());
        assertEquals(3, w.deliveries.getFirst().values().stream().mapToInt(Integer::intValue).sum());
        assertEquals(5184, w.count(DEST, CHEST));
        assertEquals(4, w.live.get(RETURNS).occupiedSlots());
        assertTrue(w.bag.isEmpty());
    }

    @Test void oneReceiverAndIndependentCeilingPermitAuthorizedOverflow() {
        var w = world(6, 1);
        var result = w.run(w.order(production(FULL, FULL * 3)), false);
        assertEquals(Map.of(CHEST, 5184L), result.produced());
        assertEquals(FULL, w.count(DEST, CHEST));
        assertEquals(2 * FULL, w.count(EXTRA, CHEST));
        assertEquals(Map.of(CHEST, FULL), result.deliveredItems());
        assertEquals(Map.of(CHEST, 1), result.deliveredBoxes());
        assertEquals(2, result.receipts().stream().filter(r -> r.flow() == Flow.SURPLUS
                && r.target().equals(EXTRA)).mapToInt(Receipt::boxes).sum());
        assertEquals(2 * FULL, result.receipts().stream().filter(r -> r.flow() == Flow.SURPLUS)
                .mapToInt(r -> r.items().get(CHEST)).sum());
        assertEquals(4, result.receipts().stream().filter(r -> r.flow() == Flow.EMPTY_BOX
                && r.target().equals(RETURNS)).mapToInt(Receipt::boxes).sum());
        assertEquals(2, w.deliveries.size());
        assertEquals(1, result.trips());
        assertEquals(1, Collections.frequency(w.opens, SHELLS));
        assertEquals(7, w.placed);
        assertEquals(7, w.recovered);
    }

    @Test void repeatedDrawsUseOnePlacementAndRecoveryPerPhysicalBox() {
        var w = world(1, 1);
        var result = w.run(w.order(production(600, 600)), false);
        assertEquals(600, w.count(DEST, CHEST));
        assertEquals(528, w.count(RETURNS, LOG));
        assertTrue(result.receipts().contains(new Receipt(RETURNS, Flow.MATERIAL, Map.of(LOG, 528), 1)));
        assertEquals(0, result.reusedSourceBoxes());
        assertFalse(result.quotaReached());
        assertEquals(1, result.trips());
        assertTrue(Collections.frequency(w.stationOpens, CHEST) > 1);
        assertEquals(2, w.placed);
        assertEquals(2, w.recovered);
        assertEquals(1, Collections.frequency(w.opens, RAW));
    }

    @Test void identicalFullBoxesRetainTheirOwnCreditsWhenOverflowIsDeliveredFirst() {
        var w = world(3, 1);
        var target = boxed(10);
        w.set(target, 1, box(Collections.nCopies(26, new ItemStack(Items.CHEST, 64)).toArray(ItemStack[]::new)));
        var goal = new Goal(CHEST, 64, FULL, FULL, List.of(), List.of(target), policy(FULL + 64));
        var result = w.run(w.order(goal), true);
        assertEquals(Outcome.COMPLETE, result.outcome());
        assertEquals(new Receipt(EXTRA, Flow.SURPLUS, Map.of(CHEST, FULL), 1), result.receipts().getFirst());
        assertEquals(Map.of(CHEST, 64), result.deliveredItems());
        assertEquals(Map.of(CHEST, 1), result.deliveredBoxes());
        assertEquals(FULL, w.count(target, CHEST));
        assertEquals(FULL, w.count(EXTRA, CHEST));
        assertEquals(1, result.trips());
        assertEquals(5, w.placed);
        assertEquals(5, w.recovered);
        assertEquals(1, Collections.frequency(w.opens, RAW));
    }

    @Test void unconfirmedPickupStopsWithoutRetryOrProduction() {
        var w = world(6, 3);
        w.uncertain = RAW;
        var order = w.order(production(FULL * 3, FULL * 3));
        var result = w.run(order, false);
        assertEquals(Outcome.UNCONFIRMED, result.outcome());
        order.resumeTurn();
        order.tick();
        assertEquals(1, Collections.frequency(w.opens, RAW));
        assertEquals(0, w.stationOpens.size());
        assertEquals(0, w.placed + w.recovered);
        assertTrue(w.deliveries.isEmpty());
    }

    @Test void reusesTheGroundShellWithoutBorrowingAnotherOne() {
        var w = world(1, 1);
        w.ground.add(w.register(box()));
        var result = w.run(w.order(production(600, 600)), true);
        assertEquals(Outcome.COMPLETE, result.outcome());
        assertEquals(600, w.count(DEST, CHEST));
        assertEquals(0, Collections.frequency(w.opens, SHELLS));
        assertEquals(1, w.placed);
        assertEquals(2, w.recovered);
        assertEquals(1, w.deliveries.size());
    }

    @Test void thresholdDoesNotStartWorkWhenAlreadySatisfied() {
        var w = world(6, 3);
        w.set(DEST, 3, box(new ItemStack(Items.CHEST, 1)));
        var result = w.run(w.order(production(FULL * 3, FULL * 3)), false);
        assertEquals(Outcome.COMPLETE, result.outcome());
        assertEquals(0, result.trips());
        assertTrue(w.opens.isEmpty());
        assertTrue(w.stationOpens.isEmpty());
        assertEquals(0, w.placed + w.recovered);
    }

    @Test void liveFullBinStopsBeforePlacementAndCrafting() {
        var w = world(2, 1);
        w.live.put(DEST, CacheSnapshot.from(1, List.of(rails(27))));
        var result = w.run(w.order(production(FULL, FULL)), false);
        assertEquals(Outcome.LIMITED, result.outcome());
        assertEquals(SkipReason.NO_CAPACITY, result.skipped().get(production(FULL, FULL)));
        assertFalse(result.quotaReached());
        assertEquals(List.of(DEST), w.opens);
        assertEquals(0, w.placed + w.recovered);
        assertTrue(w.stationOpens.isEmpty());
    }

    @Test void liveStockAtTheCeilingStopsEvenWithFreeSlots() {
        var w = world(2, 3);
        w.live.put(DEST, CacheSnapshot.from(3, List.of(box(new ItemStack(Items.CHEST, 64)))));
        var result = w.run(w.order(production(64, FULL)), true);
        assertEquals(Outcome.COMPLETE, result.outcome());
        assertEquals(List.of(DEST), w.opens);
        assertEquals(0, w.placed + w.recovered);
        assertTrue(w.stationOpens.isEmpty());
    }

    @Test void productionReranksAtEachDeliveryWithoutTrimmingBatchesAtIntermediateLevels() {
        var w = new World();
        var first = point(12);
        var second = point(14);
        w.set(first, 2, new ItemStack(Items.CHEST, 2));
        w.set(second, 2);
        w.set(RAW, 1, new ItemStack(Items.OAK_LOG, 20));
        var a = new Goal(CHEST, 64, 6, 6, List.of(), List.of(first), policy(2), List.of(3, 5));
        var b = new Goal(CHEST, 64, 6, 6, List.of(), List.of(second), policy(2), List.of(3, 5));
        var result = w.run(w.order(a, b), true);
        assertEquals(Outcome.COMPLETE, result.outcome());
        assertEquals(List.of(second, first, second, first, second),
                result.receipts().stream().map(Receipt::target).toList());
        assertTrue(result.receipts().stream().allMatch(r -> r.items().equals(Map.of(CHEST, 2))));
        assertEquals(5, result.trips());
        assertEquals(5, Collections.frequency(w.opens, RAW));
        assertEquals(5, Collections.frequency(w.stationOpens, CHEST));
        assertEquals(0, w.placed + w.recovered);
        assertEquals(6, w.count(first, CHEST));
        assertEquals(6, w.count(second, CHEST));
    }

    @Test void returnedIngredientsAreReportedAtTheActualReturnBin() {
        var recipe = new Recipe(Layout.SHAPED, 1, 1, Map.of(0, new Slot(Map.of(LOG,
                Optional.of(new Amount(STONE, 1))))), new Amount(CHEST, 1));
        var w = new World(new CraftingRecipeSnapshot(2, List.of(recipe), List.of()));
        w.remember(new ItemStack(Items.STONE));
        var target = point(15);
        w.set(RAW, 1, new ItemStack(Items.OAK_LOG, 2));
        w.set(target, 1);
        var goal = new Goal(CHEST, 64, 2, 2, List.of(), List.of(target), policy(2));
        var result = w.run(w.order(goal), true);
        assertEquals(Map.of(CHEST, 2), result.deliveredItems());
        assertEquals(List.of(new Receipt(target, Flow.DELIVERY, Map.of(CHEST, 2), 0),
                new Receipt(RETURNS, Flow.BYPRODUCT, Map.of(STONE, 2), 0)), result.receipts());
        assertFalse(result.multiLevel());
        assertEquals(2, w.count(RETURNS, STONE));
        assertEquals(1, Collections.frequency(w.opens, RETURNS));
        assertEquals(0, w.placed + w.recovered);
    }

    @Test void quotaAndMaterialShortageHaveDistinctReasonsWithoutStartingWork() {
        var w = world(0, 1);
        var base = policy(FULL);
        var blocked = new WarehouseProduction.Policy(FULL, 0, 81, base.materials(), base.stations(),
                STATION, base.overflow(), base.residues());
        var first = new Goal(CHEST, 64, 1, FULL, List.of(), List.of(DEST), blocked);
        var other = new Goal(CHEST, 64, 1, FULL, List.of(), List.of(EXTRA), base);
        var result = w.run(w.order(first, other), false);
        assertEquals(Map.of(first, SkipReason.QUOTA, other, SkipReason.NO_MATERIALS), result.skipped());
        assertTrue(result.quotaReached());
        assertEquals(Outcome.LIMITED, result.outcome());
        assertTrue(w.stationOpens.isEmpty());
        assertTrue(w.opens.isEmpty());
        assertEquals(0, w.placed + w.recovered);
    }

    @Test void interruptionBetweenReceiptsDoesNotRepeatVisitsCraftsOrDeliveries() {
        var a = world(6, 1);
        var b = world(6, 1);
        var goal = production(FULL, FULL * 3);
        var baseline = a.run(a.order(goal), false);
        var resumed = b.run(b.order(goal), true);
        assertEquals(Outcome.COMPLETE, resumed.outcome());
        assertEquals(baseline, resumed);
        assertEquals(a.opens, b.opens);
        assertEquals(a.stationOpens, b.stationOpens);
        assertEquals(a.placed, b.placed);
        assertEquals(a.recovered, b.recovered);
        assertEquals(a.deliveries, b.deliveries);
        assertEquals(2, b.deliveries.size());
        assertTrue(b.bag.isEmpty());
    }
}
