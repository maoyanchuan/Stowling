package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.client.automation.MinecraftContainerTransferPort.ActiveDeposit;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MinecraftContainerOpenHandTest {
    @ParameterizedTest
    @ValueSource(ints = {1, 20})
    void continuousReadsSwitchAndSettleOnceThenRestoreBorrowedSlots(int safeSlot) {
        var inventory = new Inventory(safeSlot);
        var hand = new MinecraftContainerOpenHand(inventory, true);
        assertFalse(hand.prepare());
        for (int tick = 0; tick < 3; tick++) assertFalse(hand.prepare());
        assertTrue(hand.prepare());
        for (int chest = 0; chest < 36; chest++) assertTrue(hand.prepare());
        assertEquals(1, inventory.changes);
        hand.restore();
        assertEquals(0, inventory.selected);
        assertEquals(safeSlot < 9 ? 0 : 2, inventory.swaps);
        assertTrue(inventory.safe.get(safeSlot));
        assertFalse(inventory.safe.get(0));
        assertEquals(2, inventory.changes);
        hand.restore();
        assertEquals(2, inventory.changes);
    }

    @Test
    void classificationKeepsSafeHandAndSelectsHotbarPickaxeWhenEmptyHandFills() {
        var inventory = new Inventory(0);
        inventory.safe.set(1, true);
        inventory.safe.set(5, true);
        inventory.pickaxeSlot = 5;
        var hand = new MinecraftContainerOpenHand(inventory, MinecraftContainerOpenHand.Mode.ON_DEMAND, false);
        assertTrue(hand.prepare());
        assertEquals(0, inventory.selected);
        inventory.safe.set(0, false);
        for (int tick = 0; tick < 4; tick++) assertFalse(hand.prepare());
        assertTrue(hand.prepare());
        hand.restore();
        assertEquals(5, inventory.selected);
        var next = new MinecraftContainerOpenHand(inventory, MinecraftContainerOpenHand.Mode.ON_DEMAND, false);
        assertTrue(next.prepare());
        assertEquals(1, inventory.changes);
    }

    @Test
    void classificationKeepsBackpackSwapOnCancelAndHonorsLockedHotbar() {
        var inventory = new Inventory(20);
        inventory.safe.set(12, true);
        inventory.pickaxeSlot = 20;
        inventory.lockedSlot = 0;
        var hand = new MinecraftContainerOpenHand(inventory, MinecraftContainerOpenHand.Mode.ON_DEMAND, false);
        assertFalse(hand.prepare());
        hand.restore();
        assertEquals(1, inventory.selected);
        assertEquals(1, inventory.swaps);
        assertTrue(inventory.selectedSafe());
        assertFalse(inventory.safe.get(20));
    }

    @Test
    void classificationRejectsUnsynchronizedOrMissingSafeHand() {
        var inventory = new Inventory(1);
        var hand = new MinecraftContainerOpenHand(inventory, MinecraftContainerOpenHand.Mode.ON_DEMAND, false);
        assertFalse(hand.prepare());
        inventory.safe.set(1, false);
        for (int tick = 0; tick < 3; tick++) assertFalse(hand.prepare());
        assertThrows(IllegalStateException.class, hand::prepare);
        hand.restore();
        assertThrows(IllegalStateException.class, hand::prepare);
        assertEquals(1, inventory.changes);
    }

    @Test
    void alreadySafeSelectionNeverAddsAWaitBetweenReads() {
        var inventory = new Inventory(0);
        var hand = new MinecraftContainerOpenHand(inventory, true);
        for (int chest = 0; chest < 36; chest++) assertTrue(hand.prepare());
        hand.restore();
        assertEquals(0, inventory.changes);
    }

    @Test
    void changedHandIsCheckedAgainBeforeEveryRead() {
        var inventory = new Inventory(0);
        var hand = new MinecraftContainerOpenHand(inventory, true);
        assertTrue(hand.prepare());
        inventory.safe.set(0, false);
        assertThrows(IllegalStateException.class, hand::prepare);
    }

    @Test
    void fullUnsafeInventoryStillRefusesToOpen() {
        var inventory = new Inventory(-1);
        var hand = new MinecraftContainerOpenHand(inventory, true);
        assertThrows(IllegalStateException.class, hand::prepare);
        hand.restore();
        assertEquals(0, inventory.changes);
    }

    @Test
    void ordinaryVisitsStillRestoreAndWaitForEveryNewHand() {
        var inventory = new Inventory(1);
        for (int chest = 0; chest < 2; chest++) {
            var hand = new MinecraftContainerOpenHand(inventory, false);
            assertFalse(hand.prepare());
            for (int tick = 0; tick < 3; tick++) assertFalse(hand.prepare());
            assertTrue(hand.prepare());
            hand.restore();
            assertEquals(0, inventory.selected);
        }
        assertEquals(4, inventory.changes);
    }

    private static final BlockPosition CHEST = new BlockPosition(0, 64, 0);

    private static NavigationPort navigation() {
        return new NavigationPort() {
            public NavigationStatus start(BlockPosition target) { return NavigationStatus.ARRIVED; }
            public NavigationStatus status(BlockPosition target) { return NavigationStatus.ARRIVED; }
            public void cancel() {}
        };
    }

    private static MinecraftContainerVisit visit(Inventory inventory, boolean allowFallback) {
        return new MinecraftContainerVisit(null, navigation(), new ContainerTarget(CHEST, "minecraft:chest"),
                false, new MinecraftContainerOpenHand(inventory, false), true, false, false, allowFallback);
    }

    @Test
    void ordinaryVisitFailsWithoutSendingUseWhenAllSlotsAreUnsafe() {
        var visit = visit(new Inventory(-1), false);
        var result = visit.openWhenPrepared(CHEST, () -> false, () -> "minecraft:chest",
                () -> { throw new AssertionError("unsafe use"); });
        assertEquals(TaskModuleState.FAILED, result.state());
        assertEquals("打开容器需要一个空背包槽位或镐，避免误放任务物品", result.message());
        assertFalse(visit.requestedOpen());
    }

    @Test
    void pickupCannotDirectlyOpenWhenTheOnlySafeInventorySlotIsLocked() {
        var inventory = new Inventory(20);
        inventory.lockedSlot = 20;
        var visit = visit(inventory, true);
        var uses = new AtomicInteger();
        var result = visit.openWhenPrepared(CHEST, () -> false, () -> "minecraft:chest", uses::incrementAndGet);
        assertEquals(TaskModuleState.FAILED, result.state());
        assertEquals(0, uses.get());
        assertEquals(0, inventory.changes);
    }

    @Test
    void initialAndResynchronizationVisitsUseTheSameDepositPolicy() {
        var target = new ContainerTarget(CHEST, "minecraft:chest");
        var items = Map.of("minecraft:redstone", 64);
        for (var entry : Map.of(
                ActiveDeposit.pickupCache(target, items, false), true,
                ActiveDeposit.collectedCache(target, items, true), true,
                ActiveDeposit.ordinary(target, items, false, true), true,
                ActiveDeposit.collectedCache(target, items, false), false,
                ActiveDeposit.ordinary(target, items, true, false), false).entrySet()) {
            var deposit = entry.getKey();
            var uses = new AtomicInteger();
            var navigation = navigation();
            var first = deposit.newVisit(null, navigation, new Inventory(-1));
            var result = first.openWhenPrepared(CHEST, () -> false, target::type, uses::incrementAndGet);
            var expected = entry.getValue() ? TaskModuleState.WAITING : TaskModuleState.FAILED;
            assertEquals(expected, result.state());
            assertEquals(entry.getValue() ? 1 : 0, uses.get());
            var reopen = deposit.reopenForResynchronization("snapshot", null, navigation,
                    new Inventory(-1));
            result = reopen.openWhenPrepared(CHEST, () -> false, target::type, uses::incrementAndGet);
            assertEquals(expected, result.state());
            assertEquals(entry.getValue() ? 2 : 0, uses.get());
        }
    }

    @Test
    void fullHandWaitsForSneakReleaseThenOpensTheMatchingBlockOnce() {
        var inventory = new Inventory(-1);
        var visit = visit(inventory, true);
        var uses = new AtomicInteger();
        var waiting = visit.openWhenPrepared(CHEST, () -> true, () -> "minecraft:chest", uses::incrementAndGet);
        assertEquals(TaskModuleState.WAITING, waiting.state());
        assertFalse(visit.requestedOpen());
        assertEquals(0, uses.get());

        visit.openWhenPrepared(CHEST, () -> false, () -> "minecraft:chest", uses::incrementAndGet);
        assertTrue(visit.requestedOpen());
        assertEquals(1, uses.get());
        visit.cancelNavigation();
        assertEquals(0, inventory.changes);
    }

    @Test
    void fullHandRejectsAReplacedBlockEvenWhileWaitingForSneakRelease() {
        var visit = visit(new Inventory(-1), true);
        Runnable noUse = () -> { throw new AssertionError("unexpected block use"); };
        visit.openWhenPrepared(CHEST, () -> true, () -> "minecraft:chest", noUse);
        var result = visit.openWhenPrepared(CHEST, () -> true, () -> "minecraft:stone", noUse);
        assertEquals(TaskModuleState.FAILED, result.state());
        assertEquals("目标方块已不是预期容器，已停止满包直接开箱 " + CHEST, result.message());
        assertFalse(visit.requestedOpen());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 20})
    void pickupStillBorrowsASafeSlotBeforeUsingTheContainer(int safeSlot) {
        var inventory = new Inventory(safeSlot);
        var visit = visit(inventory, true);
        var uses = new AtomicInteger();
        for (int tick = 0; tick < 4; tick++) {
            visit.openWhenPrepared(CHEST, () -> true, () -> "minecraft:stone", uses::incrementAndGet);
            assertEquals(0, uses.get());
        }
        visit.openWhenPrepared(CHEST, () -> true, () -> "minecraft:stone", uses::incrementAndGet);
        assertEquals(1, uses.get());
        assertTrue(inventory.selectedSafe());
        visit.cancelNavigation();
        assertEquals(2, inventory.changes);
    }

    @Test
    void safeHandSyncFailureRestoresSelectionBeforeReturningFailure() {
        var inventory = new Inventory(1);
        var visit = visit(inventory, true);
        Runnable noUse = () -> { throw new AssertionError("unexpected use before sync"); };
        visit.openWhenPrepared(CHEST, () -> false, () -> "minecraft:chest", noUse);
        inventory.safe.set(1, false);
        for (int tick = 0; tick < 3; tick++) {
            visit.openWhenPrepared(CHEST, () -> false, () -> "minecraft:chest", noUse);
        }
        var result = visit.openWhenPrepared(CHEST, () -> false, () -> "minecraft:chest", noUse);
        assertEquals(TaskModuleState.FAILED, result.state());
        assertEquals("安全手持槽位尚未同步，已停止打开容器", result.message());
        assertEquals(0, inventory.selected);
        assertFalse(visit.requestedOpen());
    }

    @Test
    void pickupReselectsFromLiveSlotsAndSettlesOnBothInitialAndReopenedVisits() {
        var target = new ContainerTarget(CHEST, "minecraft:chest");
        var deposit = ActiveDeposit.pickupCache(target, Map.of("minecraft:stone", 64), true);
        for (boolean reopen : List.of(false, true)) {
            var inventory = new Inventory(20);
            inventory.lockedSlot = 0;
            var visit = reopen ? deposit.reopenForResynchronization("snapshot", null, navigation(), inventory)
                    : deposit.newVisit(null, navigation(), inventory);
            var uses = new AtomicInteger();
            Runnable tick = () -> visit.openWhenPrepared(CHEST, () -> false, target::type, uses::incrementAndGet);
            tick.run();
            assertEquals(1, inventory.selected);
            inventory.safe.set(1, false);
            inventory.select(4);
            inventory.safe.set(21, true);
            for (int i = 0; i < 4; i++) tick.run();
            assertEquals(3, inventory.swaps);
            assertEquals(1, inventory.selected);
            for (int i = 0; i < 3; i++) tick.run();
            assertEquals(0, uses.get());
            tick.run();
            assertEquals(1, uses.get());
            assertTrue(visit.requestedOpen());
            visit.cancelNavigation();
            assertEquals(0, inventory.selected);
            assertTrue(inventory.safe.get(21));
            assertEquals(4, inventory.swaps);
        }
    }

    @Test
    void transientMainHandMismatchWaitsAgainEvenWhenTheSameSlotIsChosen() {
        var inventory = new Inventory(1) {
            private boolean firstCheck = true;

            @Override
            public boolean selectedSafe() {
                if (firstCheck) {
                    firstCheck = false;
                    return false;
                }
                return super.selectedSafe();
            }
        };
        var target = new ContainerTarget(CHEST, "minecraft:chest");
        var deposit = ActiveDeposit.pickupCache(target, Map.of("minecraft:stone", 64), true);
        var visit = deposit.newVisit(null, navigation(), inventory);
        var uses = new AtomicInteger();
        for (int i = 0; i < 8; i++) {
            visit.openWhenPrepared(CHEST, () -> false, target::type, uses::incrementAndGet);
            assertEquals(0, uses.get());
        }
        visit.openWhenPrepared(CHEST, () -> false, target::type, uses::incrementAndGet);
        assertEquals(1, uses.get());
        visit.cancelNavigation();
    }

    @Test
    void secondUnsafeHandFailsWithoutInteractingOrTakingAThirdSlot() {
        var inventory = new Inventory(1);
        var target = new ContainerTarget(CHEST, "minecraft:chest");
        var deposit = ActiveDeposit.pickupCache(target, Map.of("minecraft:stone", 64), true);
        var visit = deposit.newVisit(null, navigation(), inventory);
        Runnable noUse = () -> { throw new AssertionError("unsafe use"); };
        visit.openWhenPrepared(CHEST, () -> false, target::type, noUse);
        inventory.safe.set(1, false);
        inventory.safe.set(20, true);
        for (int i = 0; i < 4; i++) visit.openWhenPrepared(CHEST, () -> false, target::type, noUse);
        inventory.safe.set(inventory.selected, false);
        inventory.safe.set(3, true);
        for (int i = 0; i < 3; i++) {
            assertEquals(TaskModuleState.WAITING,
                    visit.openWhenPrepared(CHEST, () -> false, target::type, noUse).state());
        }
        var result = visit.openWhenPrepared(CHEST, () -> false, target::type, noUse);
        assertEquals(TaskModuleState.FAILED, result.state());
        assertEquals("安全手持槽位尚未同步，已停止打开容器", result.message());
        assertEquals(0, inventory.selected);
        assertEquals(2, inventory.swaps);
        assertFalse(visit.requestedOpen());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void reselectingIntoAFullPackStillChecksTargetAndSneak(boolean matchingBlock) {
        var target = new ContainerTarget(CHEST, "minecraft:chest");
        var deposit = ActiveDeposit.pickupCache(target, Map.of("minecraft:stone", 64), true);
        var inventory = new Inventory(1);
        var visit = deposit.newVisit(null, navigation(), inventory);
        var uses = new AtomicInteger();
        visit.openWhenPrepared(CHEST, () -> false, target::type, uses::incrementAndGet);
        inventory.safe.set(1, false);
        for (int i = 0; i < 4; i++) {
            visit.openWhenPrepared(CHEST, () -> true, target::type, uses::incrementAndGet);
        }
        assertEquals(0, inventory.selected);
        assertEquals(0, uses.get());
        var result = visit.openWhenPrepared(CHEST, () -> false,
                () -> matchingBlock ? target.type() : "minecraft:stone", uses::incrementAndGet);
        assertEquals(matchingBlock ? TaskModuleState.WAITING : TaskModuleState.FAILED, result.state());
        assertEquals(matchingBlock ? 1 : 0, uses.get());
    }

    @Test
    void disabledPickupAndClassificationDoNotReselectEvenWhenAnotherSlotIsSafe() {
        var target = new ContainerTarget(CHEST, "minecraft:chest");
        var items = Map.of("minecraft:stone", 64);
        for (var deposit : List.of(ActiveDeposit.pickupCache(target, items, false),
                ActiveDeposit.ordinary(target, items, true, false),
                ActiveDeposit.collectedCache(target, items, true))) {
            var inventory = new Inventory(1);
            var visit = deposit.newVisit(null, navigation(), inventory);
            Runnable noUse = () -> { throw new AssertionError("unsafe use"); };
            visit.openWhenPrepared(CHEST, () -> false, target::type, noUse);
            inventory.safe.set(1, false);
            inventory.safe.set(2, true);
            for (int i = 0; i < 3; i++) visit.openWhenPrepared(CHEST, () -> false, target::type, noUse);
            assertEquals(TaskModuleState.FAILED,
                    visit.openWhenPrepared(CHEST, () -> false, target::type, noUse).state());
            assertEquals(0, inventory.selected);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void foodUsesTheCurrentHandAtMostOnceWithoutRetryingStandingOrSelectingASlot(boolean inPlace) {
        var visit = MinecraftContainerVisit.inPlace(null, new ContainerTarget(CHEST, "minecraft:chest"));
        var uses = new AtomicInteger();
        var standingChecks = new AtomicInteger();
        for (int tick = 0; tick < 5; tick++) {
            visit.openInPlace(false, () -> {
                standingChecks.incrementAndGet();
                return inPlace;
            }, uses::incrementAndGet);
        }
        assertEquals(1, standingChecks.get());
        assertEquals(inPlace ? 1 : 0, uses.get());
        assertEquals(inPlace, visit.requestedOpen());
    }

    private static class Inventory implements MinecraftContainerOpenHand.HandAccess {
        private final List<Boolean> safe = new ArrayList<>(Collections.nCopies(36, false));
        private int selected;
        private int changes;
        private int swaps;
        private int lockedSlot = -1;
        private int pickaxeSlot = -1;

        private Inventory(int safeSlot) {
            if (safeSlot >= 0) safe.set(safeSlot, true);
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public int selected() {
            return selected;
        }

        @Override
        public boolean pickaxe(int index) { return index == pickaxeSlot; }

        @Override
        public boolean selectedSafe() {
            return safe.get(selected);
        }

        @Override
        public boolean fullWithoutSafeSlot() {
            return !safe.contains(true);
        }

        @Override
        public boolean locked(int index) {
            return index == lockedSlot;
        }

        @Override
        public List<Boolean> safeSlots() {
            var available = new ArrayList<>(safe);
            if (lockedSlot >= 0) available.set(lockedSlot, false);
            return available;
        }

        @Override
        public void select(int index) {
            if (selected != index) changes++;
            selected = index;
        }

        @Override
        public void swap(int inventoryIndex) {
            Collections.swap(safe, selected, inventoryIndex);
            swaps++;
            changes++;
        }
    }
}
