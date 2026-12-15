package dev.stowling.backpack;

import dev.stowling.automation.PlayerInventorySlot;
import dev.stowling.automation.PlayerInventorySnapshot;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackpackModuleTest {
    private static final String ITEM = "minecraft:ender_pearl";
    private static final String NAMED = ITEM + "#named";

    private static List<PlayerInventorySlot> emptySlots() {
        return new ArrayList<>(IntStream.range(0, 36)
                .mapToObj(PlayerInventorySlot::empty).toList());
    }

    private static PlayerInventorySnapshot inventory() {
        var slots = emptySlots();
        slots.set(0, new PlayerInventorySlot(0, ITEM, ITEM, 11, 16, List.of(), 0, 0));
        slots.set(1, new PlayerInventorySlot(1, ITEM, ITEM, 7, 16, List.of(), 0, 0));
        slots.set(2, new PlayerInventorySlot(2, NAMED, ITEM, 3, 16, List.of(), 0, 0));
        return new PlayerInventorySnapshot(Map.of(ITEM, 18, NAMED, 3), Map.of(), Map.of(), slots);
    }

    private static void put(List<PlayerInventorySlot> slots, int index, String key, int count,
            int maxCount) {
        slots.set(index, new PlayerInventorySlot(index, key, key, count, maxCount, List.of(), 0, 0));
    }

    private static BackpackModule.Contents inspect(List<PlayerInventorySlot> slots, Set<Integer> locks) {
        var counts = new LinkedHashMap<String, Integer>();
        slots.stream().filter(slot -> slot.count() > 0)
                .forEach(slot -> counts.merge(slot.key(), slot.count(), Integer::sum));
        var snapshot = new PlayerInventorySnapshot(counts, Map.of(), Map.of(), slots);
        var module = new BackpackModule(PlayerInventorySnapshot.protection(Map.of()), ignored -> {});
        module.restoreLocks(snapshot);
        module.setLocked(locks, true, "测试");
        return module.inspect(snapshot).orElseThrow();
    }

    @Test
    void logsCapacityScopeAndProtectedStacksWithoutChangingCapacity() {
        var slots = emptySlots();
        for (int i = 9; i < 36; i++) put(slots, i, ITEM, 16, 16);
        var log = new dev.stowling.v2.runtime.TaskDiagnosticLog();
        int room = dev.stowling.v2.runtime.TaskTrace.within(log, java.util.UUID.randomUUID(), "TASK", "1", "STORE",
                () -> inspect(slots, Set.of(9)).cargoRemainingCapacity(ITEM, 16));
        assertEquals(0, room);
        var events = log.read(0, 10).events();
        assertTrue(events.getFirst().details().contains("minecraft:ender_pearl=16"));
        assertTrue(events.getLast().details().contains("主背包不足一组"));
    }

    @Test
    void emptyInventoryOffersOnlyTwentySevenOrdinaryCargoSlots() {
        var view = inspect(emptySlots(), Set.of());
        assertEquals(36, view.freeSlots());
        assertEquals(27, view.cargoFreeSlots());
        assertEquals(9, view.hotbarFreeSlots());
        assertEquals(27, view.pickupFreeSlots());
    }

    @Test
    void cargoCanTopUpOnlyMainInventoryStacksWhilePickupCanTopUpBothRegions() {
        var slots = emptySlots();
        put(slots, 8, ITEM, 8, 16);
        put(slots, 9, ITEM, 8, 16);
        put(slots, 35, NAMED, 5, 16);
        var view = inspect(slots, Set.of());
        assertEquals(25, view.cargoFreeSlots());
        assertEquals(8, view.cargoRemainingCapacity(ITEM, 16) - view.cargoFreeSlots() * 16);
        assertEquals(25 * 16 + 11, view.cargoRemainingCapacity(NAMED, 16));
        assertEquals(33 * 16 + 16, view.remainingCapacity(ITEM, 16));
        assertEquals(24 * 16 + 16, view.pickupRemainingCapacity(ITEM, 16));
    }

    @Test
    void pickupAtTheLimitCanOnlyTopUpExistingStacks() {
        var slots = emptySlots();
        put(slots, 0, "minecraft:diamond_pickaxe", 1, 1);
        put(slots, 1, "minecraft:bread", 20, 64);
        for (int index = 2; index < 29; index++) {
            put(slots, index, ITEM, 16, 16);
        }
        put(slots, 2, ITEM, 8, 16);
        var view = inspect(slots, Set.of(0, 1));
        assertEquals(7, view.freeSlots());
        assertEquals(0, view.hotbarFreeSlots());
        assertEquals(7, view.cargoFreeSlots());
        assertEquals(0, view.pickupFreeSlots());
        assertEquals(8, view.pickupRemainingCapacity(ITEM, 16));
        assertEquals(0, view.pickupRemainingCapacity(NAMED, 16));

        put(slots, 29, NAMED, 16, 16);
        assertEquals(0, inspect(slots, Set.of(0, 1)).pickupFreeSlots());
    }

    @Test
    void twelveLockedHalfStacksLimitPickupToActualSpaceAndCannotBeToppedUp() {
        var slots = emptySlots();
        for (int index = 0; index < 12; index++) {
            put(slots, index, ITEM, 8, 16);
        }
        var view = inspect(slots, Set.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11));
        assertEquals(24, view.freeSlots());
        assertEquals(0, view.hotbarFreeSlots());
        assertEquals(24, view.cargoFreeSlots());
        assertEquals(24, view.pickupFreeSlots());
        assertEquals(24 * 16, view.remainingCapacity(ITEM, 16));
        assertEquals(24 * 16, view.cargoRemainingCapacity(ITEM, 16));
        assertEquals(24 * 16, view.pickupRemainingCapacity(ITEM, 16));
    }

    @Test
    void capacityAndCargoRespectWholeStacksAndReleaseLegacyEmptySlots() {
        var saved = new AtomicReference<>(PlayerInventorySnapshot.locks(Set.of(0, 35)));
        var module = new BackpackModule(saved.get(), saved::set);
        module.restoreLocks(inventory());
        var view = module.inspect(inventory()).orElseThrow();

        assertEquals(33, view.freeSlots());
        assertEquals(33 * 16 + 9, view.remainingCapacity(ITEM, 16));
        assertEquals(33 * 16 + 13, view.remainingCapacity(NAMED, 16));
        assertEquals(33, view.remainingCapacity("minecraft:diamond_pickaxe", 1));
        assertEquals(Map.of(ITEM, 11), view.protectedItems());
        assertEquals(Map.of(ITEM, 7, NAMED, 3), view.unlockedItems());
        assertEquals(Map.of(ITEM, 7, NAMED, 1), view.availableFrom(Map.of(ITEM, 18, NAMED, 1)));

        module.setLocked(Set.of(1), true, "任务 A");
        assertEquals(Set.of(0, 1), saved.get().stackLocks().keySet());
        assertEquals(Set.of("任务 A"), module.lockSources().get(1));
        var updated = module.inspect(inventory()).orElseThrow();
        assertEquals(33 * 16, updated.remainingCapacity(ITEM, 16));
        assertEquals(33 * 16 + 9, view.remainingCapacity(ITEM, 16));
    }

    @Test
    void inspectionCannotMigrateOrMistakeAnIncompleteInventoryForEmptySlots() {
        var old = new PlayerInventorySnapshot(Map.of(ITEM, 1));
        var saved = new AtomicReference<>(old);
        var module = new BackpackModule(old, saved::set);
        assertTrue(module.inspect(inventory()).isEmpty());
        module.restoreLocks(old);
        assertEquals(old, saved.get());
        module.restoreLocks(inventory());
        assertEquals(Set.of(0, 1), saved.get().stackLocks().keySet());
        assertTrue(module.inspect(old).isEmpty());
    }

    @Test
    void failedSaveKeepsPreviousLocks() {
        var existing = new PlayerInventorySnapshot.StackLock(
                new PlayerInventorySnapshot.Stack(ITEM, 11), Set.of("任务 A"));
        var module = new BackpackModule(PlayerInventorySnapshot.protection(Map.of(0, existing)), snapshot -> {
            throw new IllegalStateException("save failed");
        });
        module.restoreLocks(inventory());
        assertThrows(IllegalStateException.class, () -> module.setLocked(Set.of(1), true, "任务 B"));
        assertEquals(Set.of(0), module.lockedSlots());
    }

    @Test
    void movingViaCursorThenMergingKeepsTheOwnersOnTheResultingStack() {
        var module = new BackpackModule(PlayerInventorySnapshot.protection(Map.of()), ignored -> {});
        module.restoreLocks(inventory());
        module.setLocked(Set.of(0), true, "任务 A");
        module.setLocked(Set.of(1), true, "任务 B");
        // Take the second stack off the grid; the first stack retains its own lock.
        var slots = new ArrayList<>(inventory().slots());
        slots.set(1, PlayerInventorySlot.empty(1));
        var onCursor = new PlayerInventorySnapshot(Map.of(ITEM, 11, NAMED, 3), Map.of(),
                Map.of(), slots, 1, Set.of(), Map.of(), new PlayerInventorySnapshot.Stack(ITEM, 7));
        module.restoreLocks(onCursor);
        assertEquals(Map.of(0, Set.of("任务 A")), module.lockSources());
        slots.set(8, new PlayerInventorySlot(8, ITEM, ITEM, 7, 16, List.of(), 0, 0));
        module.restoreLocks(new PlayerInventorySnapshot(inventory().itemCounts(), Map.of(), Map.of(), slots));
        assertEquals(Map.of(0, Set.of("任务 A"), 8, Set.of("任务 B")), module.lockSources());
        slots.set(0, new PlayerInventorySlot(0, ITEM, ITEM, 8, 16, List.of(), 0, 0));
        module.restoreLocks(new PlayerInventorySnapshot(Map.of(ITEM, 15, NAMED, 3), Map.of(), Map.of(), slots));
        slots.set(0, new PlayerInventorySlot(0, ITEM, ITEM, 15, 16, List.of(), 0, 0));
        slots.set(8, PlayerInventorySlot.empty(8));
        module.restoreLocks(new PlayerInventorySnapshot(Map.of(ITEM, 15, NAMED, 3), Map.of(), Map.of(), slots));
        assertEquals(Map.of(0, Set.of("任务 A", "任务 B")), module.lockSources());
    }

    @Test
    void onlyConfirmedOutgoingItemsAreDebitedFromTheirOwnLedger() {
        var ledger = new BackpackLedger();
        ledger.recordReceived(ITEM, 64);
        ledger.recordReceived(NAMED, 1);
        assertEquals(20, ledger.recordRemoved(ITEM, 20));
        assertEquals(Map.of(ITEM, 44, NAMED, 1), ledger.items());
        assertEquals(44, ledger.recordRemoved(ITEM, 50));
        assertEquals(Map.of(NAMED, 1), ledger.items());
    }
}
