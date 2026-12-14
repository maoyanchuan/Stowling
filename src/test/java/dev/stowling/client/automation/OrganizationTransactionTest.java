package dev.stowling.client.automation;

import static dev.stowling.client.automation.IndependentClassificationWorld.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.runtime.modules.StorageAutomationPort.QuotaDelivery;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.world.SimpleContainer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OrganizationTransactionTest {
    @BeforeAll static void init() { MinecraftTestBootstrap.initialize(); }

    @Test void realVisitsReturnEmptyShellAndRefillLooseStacks(@TempDir Path path) throws Exception {
        run(path, "REFILL");
    }

    @Test void realVisitsMergeTwoPartialBoxesWithoutLosingMaterial(@TempDir Path path) throws Exception {
        run(path, "MERGE");
    }

    @Test void overflowFailureReturnsBorrowedBox(@TempDir Path path) throws Exception {
        run(path, "OVERFLOW_BOX");
    }

    @Test void stopDuringRefillFinishesOnlyTheCurrentBox(@TempDir Path path) throws Exception {
        run(path, "STOP");
    }

    @Test void fullBackpackStillSortsAndNeverBorrows(@TempDir Path path) throws Exception {
        run(path, "FULL");
    }

    @Test void differentOverflowBoxesShareOneTripWithoutStocktake(@TempDir Path path) throws Exception {
        run(path, "TWO");
    }

    @Test void stickChestMovesFiveBoxesBeforeSortingOnce(@TempDir Path path) throws Exception {
        run(path, "BATCH");
    }

    @Test void fillsFreedSlotsBeforeLeavingWithExcessBoxes(@TempDir Path path) throws Exception {
        run(path, "BATCH_FILL");
    }

    @Test void undoesFillBeforeReturningUndeliveredBoxes(@TempDir Path path) throws Exception {
        run(path, "BATCH_FILL_RETURN");
    }

    @Test void waitsForVerificationWhenFillIsUnconfirmed(@TempDir Path path) throws Exception {
        run(path, "BATCH_FILL_UNKNOWN");
    }

    @Test void partialDepositContinuesWithJustTheRemainder(@TempDir Path path) throws Exception {
        run(path, "BATCH_SPLIT");
    }

    @Test void noFurtherSpaceReturnsJustTheRemainder(@TempDir Path path) throws Exception {
        run(path, "BATCH_RETURN");
    }

    @Test void twoFreeSlotsLimitEachTrip(@TempDir Path path) throws Exception {
        run(path, "BATCH_LIMIT");
    }

    @Test void cancellationFinishesOneBatch(@TempDir Path path) throws Exception {
        run(path, "BATCH_STOP");
    }

    @Test void uncertainDepositStopsWithoutDoubleBooking(@TempDir Path path) throws Exception {
        run(path, "BATCH_UNKNOWN");
    }

    @Test void fullEmptyBoxWarehouseLeavesOnlyShellInBackpack(@TempDir Path path) throws Exception {
        run(path, "REFILL_RETURN");
    }

    @Test void nineRailChestsShareEightFreeHotbarSlots(@TempDir Path path) throws Exception {
        run(path, "REFILL_RAILS");
    }

    @Test void uncertainShellDeliveryNeverRepeatsRefill(@TempDir Path path) throws Exception {
        run(path, "REFILL_UNKNOWN");
    }

    @Test void stopBetweenTwoRefillsStillReturnsPendingShells(@TempDir Path path) throws Exception {
        run(path, "REFILL_STOP");
    }

    @Test void onlyRemainingShellsGoToSecondWarehouseChest(@TempDir Path path) throws Exception {
        run(path, "REFILL_SPLIT");
    }

    private void run(Path path, String scenario) throws Exception {
        // Reuse the physical inventory and shulker adapters in the local game fixture.
        var suite = new MaterialCollectionWorld.GameFixture().loadClass(getClass().getName());
        var method = suite.getDeclaredMethod("scenario", Path.class, String.class);
        method.setAccessible(true);
        method.invoke(null, path, scenario);
    }

    private static ItemStack box(int count) {
        var item = new ItemStack(Items.SHULKER_BOX);
        item.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(
                List.of(new ItemStack(Items.STICK, count))));
        return item;
    }

    private static void scenario(Path path, String kind) throws Exception {
        var world = new IndependentClassificationWorld(path);
        var game = world.game;
        boolean stop = kind.equals("STOP");
        boolean full = kind.equals("FULL");
        boolean refill = kind.startsWith("REFILL") || stop || full;
        boolean rails = kind.equals("REFILL_RAILS");
        boolean two = kind.equals("TWO");
        boolean batch = kind.startsWith("BATCH");
        boolean fill = kind.startsWith("BATCH_FILL");
        boolean overflow = kind.equals("OVERFLOW_BOX") || two || batch;
        var policy = new StoragePolicy(StorageMode.MIXED, 50, true, null, refill,
                overflow || rails ? 27 : 16, null, rails, batch ? "compact-loose" : "none");
        world.bind(BIN, net.minecraft.world.level.block.Blocks.GLASS.defaultBlockState(), policy);
        world.configure(false);
        var context = world.context;
        var source = new ContainerTarget(BIN, "minecraft:barrel", null, policy);
        var dest = new ContainerTarget(EMPTY, "minecraft:barrel");
        game.chest(EMPTY);
        if (full) {
            for (int i = 0; i < game.backpack.getContainerSize(); i++) {
                game.backpack.setItem(i, new ItemStack(Items.GLASS, 64));
            }
        }
        if (kind.equals("REFILL_RETURN")) {
            for (int i = 0; i < 27; i++) game.containers.get(EMPTY).setItem(i, box(12));
        }
        var targets = List.of(source, source);
        boolean multiple = kind.equals("REFILL_STOP") || kind.equals("REFILL_SPLIT");
        if (multiple) {
            game.chest(BIN, box(15), box(20), box(25));
            game.chest(NEXT);
            if (kind.equals("REFILL_SPLIT")) {
                for (int i = 0; i < 25; i++) game.containers.get(EMPTY).setItem(i, box(12));
            }
        } else if (rails) {
            game.backpack.setItem(0, new ItemStack(Items.GOLDEN_CARROT, 40));
            var inventory = context.inventory();
            inventory.observe();
            inventory.setLocked(inventory.view(false, true, Map.of()).revision(), 0, true);
            var railBox = new ItemStack(Items.SHULKER_BOX);
            railBox.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(
                    Collections.nCopies(27, new ItemStack(Items.RAIL, 64))));
            targets = java.util.stream.IntStream.range(0, 9).mapToObj(i ->
                    new ContainerTarget(i == 0 ? BIN : MaterialCollectionWorld.at(20 + i),
                            "minecraft:barrel", null, policy)).toList();
            for (var target : targets) game.chest(target.position(), railBox);
        } else if (batch) {
            var chest = new SimpleContainer(54);
            game.containers.put(BIN, chest);
            var fullBox = new ItemStack(Items.SHULKER_BOX);
            fullBox.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(
                    Collections.nCopies(27, new ItemStack(Items.STICK, 64))));
            for (int i = 0; i < 32; i++) chest.setItem(i, fullBox.copy());
            for (int i = 32; i < 54; i++) chest.setItem(i, new ItemStack(Items.STICK, 64));
            for (int i = 0; i < 3; i++) game.backpack.setItem(i, fullBox.copy());
            if (kind.equals("BATCH_LIMIT")) {
                for (int i = 3; i < 34; i++) game.backpack.setItem(i, new ItemStack(Items.GLASS, 64));
            }
            if (kind.equals("BATCH_SPLIT") || kind.equals("BATCH_RETURN") || kind.equals("BATCH_FILL_RETURN")) {
                for (int i = 0; i < 25; i++) game.containers.get(EMPTY).setItem(i, box(12));
                game.chest(NEXT);
            }
            if (kind.equals("BATCH_UNKNOWN")) {
                game.fault = new MaterialCollectionWorld.Fault(EMPTY, false, 2, 1, false);
            }
            if (fill) {
                for (int i = 9; i < 15; i++) game.backpack.setItem(i, new ItemStack(Items.STICK, 64));
                context.workspace().recordManagedAcquired("minecraft:stick", 384);
                if (kind.equals("BATCH_FILL_UNKNOWN")) {
                    game.fault = new MaterialCollectionWorld.Fault(BIN, false, 64, 1, false);
                }
            }
        } else if (two) {
            var other = new ItemStack(Items.SHULKER_BOX);
            other.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(
                    List.of(new ItemStack(Items.GLASS, 12))));
            game.chest(BIN, box(15), other);
        } else if (kind.equals("MERGE") || stop) game.chest(BIN, box(15), box(37));
        else game.chest(BIN, box(15));
        if (kind.equals("REFILL_UNKNOWN")) {
            game.fault = new MaterialCollectionWorld.Fault(EMPTY, false, 0, 1, false);
        }
        var slots = game.containers.get(BIN).getItems();
        var job = OrganizationPlan.jobs(slots, policy, 27).getFirst();
        assertEquals(refill ? "REFILL" : overflow ? "OVERFLOW_BOX" : kind, job.kind().name());
        var field = IndependentClassificationWorld.class.getDeclaredField("containers");
        field.setAccessible(true);
        var containers = (MinecraftContainerModule) field.get(world);
        var shulkers = IndependentClassificationWorld.class.getDeclaredField("shulkers");
        shulkers.setAccessible(true);
        var port = ((MinecraftShulkerOperations) shulkers.get(world)).forAccount(context);
        var sortPasses = new java.util.ArrayList<Integer>();
        OrganizationModule.Rearrange sort = (target, next) -> new TaskModuleExecutor() {
            boolean moved;
            public TaskModuleResult start() { return tick(); }
            public TaskModuleResult tick() {
                var current = game.containers.get(target.position()).getItems();
                var choice = next.apply(List.copyOf(current));
                if (choice.isEmpty()) return TaskModuleResult.succeeded("排好");
                if (!moved) sortPasses.add(game.visits.size());
                moved = true;
                var result = choice.get().apply(current);
                for (int i = 0; i < current.size(); i++) current.set(i, result.get(i));
                return TaskModuleResult.running("移动一格");
            }
            public void cancel() {}
        };
        var site = MinecraftStorageAutomation.constraints(context.shulkerPolicy(), DIMENSION, source,
                null, null, Set.of(), Set.of());
        var destinations = kind.equals("BATCH_SPLIT") || kind.equals("REFILL_SPLIT")
                ? List.of(dest, new ContainerTarget(NEXT, "minecraft:barrel")) : List.of(dest);
        var action = new OrganizationModule(context, containers, sort, port, target -> site,
                targets, overflow ? destinations : List.of(),
                overflow ? List.of() : destinations);
        var receipts = new java.util.ArrayList<Integer>();
        if (fill) action.restoreQuotaOnly(new QuotaDelivery("minecraft:stick", 384, 64, receipts::add));
        else if (batch) action.restoreQuotaOnly();
        var result = action.start();
        for (int i = 0; i < 400 && (result.state() == TaskModuleState.RUNNING
                || result.state() == TaskModuleState.WAITING); i++) {
            if (kind.equals("OVERFLOW_BOX") && !game.backpack.isEmpty()) world.blocked.add(EMPTY);
            if (kind.equals("BATCH_STOP") && !game.visits.isEmpty()) action.requestStop();
            if (stop && game.containers.containsKey(MaterialCollectionWorld.SITE)) action.requestStop();
            if (kind.equals("REFILL_STOP") && game.visits.size() >= 6) {
                if (game.visits.size() == 6) assertFalse(action.safeToStop());
                action.requestStop();
            }
            result = action.tick();
        }
        if (multiple) {
            boolean stopped = kind.equals("REFILL_STOP");
            assertEquals(stopped ? TaskModuleState.FAILED : TaskModuleState.SUCCEEDED, result.state());
            assertTrue(action.safeToStop());
            assertTrue(game.backpack.isEmpty());
            assertEquals(stopped ? 35 : 60, MaterialCollectionWorld.counts(game.containers.get(BIN))
                    .get("minecraft:stick"));
            var visits = game.visits.stream().filter(v -> v.at().equals(EMPTY) || v.at().equals(NEXT)).toList();
            assertEquals(stopped ? 1 : 2, visits.size());
            assertEquals(Map.of("minecraft:shulker_box", stopped ? 2 : 3), visits.getFirst().offered());
            if (!stopped) assertEquals(Map.of("minecraft:shulker_box", 1), visits.getLast().offered());
            return;
        }
        if (rails) {
            assertEquals(TaskModuleState.SUCCEEDED, result.state(), result.message());
            for (var target : targets) {
                assertEquals(Map.of("minecraft:rail", 1728),
                        MaterialCollectionWorld.counts(game.containers.get(target.position())));
            }
            var returns = game.visits.stream().filter(v -> v.at().equals(EMPTY)).toList();
            assertEquals(List.of(8, 1), returns.stream().map(v -> v.offered()
                    .values().stream().mapToInt(Integer::intValue).sum()).toList());
            assertEquals(8, game.visits.stream().takeWhile(v -> !v.at().equals(EMPTY))
                    .filter(v -> !v.withdrawal() && v.offered().containsKey("minecraft:rail")).count());
            assertEquals(Map.of("minecraft:golden_carrot", 40), MaterialCollectionWorld.counts(game.backpack));
            assertEquals(Set.of(0), context.inventory().lockedSlots());
            return;
        }
        if (fill) {
            var stick = "minecraft:stick";
            assertEquals(Map.of(stick, 320), game.visits.get(1).offered());
            assertEquals(BIN, game.visits.get(1).at());
            if (kind.equals("BATCH_FILL_UNKNOWN")) {
                assertEquals(Map.of(stick, 1), result.unconfirmed());
                assertEquals(List.of(64), receipts);
                assertEquals(2, game.visits.size());
                return;
            }
            assertEquals(EMPTY, game.visits.get(2).at());
            boolean rollback = kind.equals("BATCH_FILL_RETURN");
            assertEquals(rollback ? TaskModuleState.FAILED : TaskModuleState.SUCCEEDED, result.state());
            assertEquals(rollback ? List.of() : List.of(320), receipts);
            assertEquals(rollback ? 384 : 64, MaterialCollectionWorld.counts(game.backpack).get(stick));
            assertEquals(rollback ? 30 : 27, slots.stream().filter(MinecraftItemIdentity::isBox).count());
            assertEquals(rollback ? 22 : 27, slots.stream().filter(s -> s.is(Items.STICK)).count());
            if (rollback) {
                assertEquals(Map.of(stick, 320), game.visits.get(3).offered());
                assertTrue(game.visits.get(3).withdrawal());
                assertEquals(5, game.visits.size());
            } else {
                assertEquals(List.of(2), sortPasses);
                assertEquals(3, game.visits.size());
                assertEquals(EMPTY, world.position);
            }
            return;
        }
        if (batch) {
            verifyBatch(kind, game, sortPasses, result);
            return;
        }
        if (kind.equals("REFILL_RETURN") || kind.equals("REFILL_UNKNOWN")) {
            assertEquals(TaskModuleState.FAILED, result.state());
            assertEquals(Map.of("minecraft:shulker_box", 1), MaterialCollectionWorld.counts(game.backpack));
            assertEquals(Map.of("minecraft:stick", 15),
                    MaterialCollectionWorld.counts(game.containers.get(BIN)));
            assertEquals(kind.equals("REFILL_UNKNOWN") ? Map.of("minecraft:shulker_box", 1) : Map.of(),
                    result.unconfirmed());
            assertEquals(List.of(BIN, MaterialCollectionWorld.SITE, BIN, EMPTY),
                    game.visits.stream().map(MaterialCollectionWorld.Visit::at).toList());
            return;
        }
        assertEquals(overflow && !two || stop || full ? TaskModuleState.FAILED : TaskModuleState.SUCCEEDED,
                result.state(), result.message());
        if (full) {
            assertTrue(game.visits.isEmpty());
            assertTrue(ItemStack.matches(box(15), slots.get(16)));
            assertTrue(game.backpack.getItems().stream().allMatch(s -> s.is(Items.GLASS) && s.getCount() == 64));
            return;
        }
        assertTrue(game.backpack.isEmpty());
        assertFalse(game.containers.containsKey(MaterialCollectionWorld.SITE));
        if (two) {
            assertTrue(game.containers.get(BIN).isEmpty());
            assertEquals(2, MaterialCollectionWorld.counts(game.containers.get(EMPTY)).size());
            assertTrue(game.reads.isEmpty());
            assertEquals(2, game.visits.size());
            assertEquals(2, game.visits.getFirst().offered().size());
            return;
        }
        assertEquals(overflow ? 0 : 1, MaterialCollectionWorld.counts(game.containers.get(EMPTY))
                .values().stream().mapToInt(Integer::intValue).sum());
        var remaining = slots.stream().filter(s -> !s.isEmpty()).toList();
        if (stop) {
            assertEquals(2, remaining.size());
            assertTrue(remaining.stream().anyMatch(s -> ItemStack.matches(box(37), s)));
            assertTrue(remaining.stream().anyMatch(s -> ItemStack.matches(new ItemStack(Items.STICK, 15), s)));
            return;
        }
        assertEquals(1, remaining.size());
        if (refill) assertTrue(ItemStack.matches(new ItemStack(Items.STICK, 15), remaining.getFirst()));
        else assertTrue(ItemStack.matches(box(overflow ? 15 : 52), remaining.getFirst()));
    }

    private static void verifyBatch(String kind, MaterialCollectionWorld game,
            List<Integer> sortPasses, TaskModuleResult result) {
        var visits = game.visits;
        assertTrue(game.reads.isEmpty());
        assertEquals(BIN, visits.getFirst().at());
        var key = visits.getFirst().offered().keySet().iterator().next();
        boolean limited = kind.equals("BATCH_LIMIT");
        assertEquals(Map.of(key, limited ? 2 : 5), visits.getFirst().offered());
        assertEquals(EMPTY, visits.get(1).at());
        assertEquals(visits.getFirst().offered(), visits.get(1).offered());
        if (kind.equals("BATCH_UNKNOWN")) {
            assertEquals(Map.of(key, 1), result.unconfirmed());
            assertEquals(2, visits.size());
            return;
        }
        assertEquals(3, MaterialCollectionWorld.counts(game.backpack).get(key));
        if (kind.equals("BATCH_RETURN")) {
            assertEquals(TaskModuleState.FAILED, result.state());
            assertEquals(3, visits.size());
            assertEquals(BIN, visits.getLast().at());
            assertEquals(Map.of(key, 3), visits.getLast().offered());
            assertEquals(30, MaterialCollectionWorld.counts(game.containers.get(BIN)).get(key));
            assertEquals(List.of(3), sortPasses);
            return;
        }
        assertEquals(27, MaterialCollectionWorld.counts(game.containers.get(BIN)).get(key));
        if (kind.equals("BATCH_STOP")) {
            assertEquals(TaskModuleState.FAILED, result.state());
            assertEquals(2, visits.size());
            return;
        }
        assertEquals(TaskModuleState.SUCCEEDED, result.state(), result.message());
        assertEquals(List.of(visits.size()), sortPasses);
        if (kind.equals("BATCH_SPLIT")) {
            assertEquals(3, visits.size());
            assertEquals(NEXT, visits.getLast().at());
            assertEquals(Map.of(key, 3), visits.getLast().offered());
        } else if (limited) {
            assertEquals(List.of(2, 2, 1), visits.stream().filter(v -> v.withdrawal())
                    .map(v -> v.offered().get(key)).toList());
        } else assertEquals(2, visits.size());
        var slots = game.containers.get(BIN).getItems();
        assertTrue(slots.subList(0, 22).stream().allMatch(s -> s.is(Items.STICK)));
        assertTrue(slots.subList(22, 49).stream().allMatch(MinecraftItemIdentity::isBox));
        assertTrue(slots.subList(49, 54).stream().allMatch(ItemStack::isEmpty));
    }
}
