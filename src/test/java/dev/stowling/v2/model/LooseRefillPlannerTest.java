package dev.stowling.v2.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import org.junit.jupiter.api.Test;

class LooseRefillPlannerTest {
    @Test
    void oldPoliciesAndTheDefaultLeaveRefillingDisabled() {
        StoragePolicy legacy = new Gson().fromJson("""
                {"mode":"MIXED","loosePercent":50,"allowPartialBoxes":false}
                """, StoragePolicy.class);
        assertFalse(legacy.refillLoose());
        assertFalse(StoragePolicy.DEFAULT.refillLoose());
        assertEquals(0, refill(legacy, 54, 64, 0, 0, 27 * 64));
    }

    @Test
    void restoresOnlyTheDeficitEvenWhenOnlyFullBoxesMayBePacked() {
        StoragePolicy policy = policy(StorageMode.MIXED, true);
        assertFalse(policy.allowPartialBoxes());
        assertEquals(2 * 64, refill(policy, 54, 64, 25 * 64, 0, 27 * 64));
        assertEquals(0, refill(policy, 54, 64, 27 * 64, 0, 27 * 64));
        assertEquals(0, refill(policy, 54, 64, 28 * 64, 0, 27 * 64));
    }

    @Test
    void stopsAtAvailableBoxStockAndReplansAfterPlayersChangeTheChest() {
        StoragePolicy policy = policy(StorageMode.MIXED, true);
        assertEquals(64, refill(policy, 54, 64, 25 * 64, 0, 64));
        assertEquals(3, refill(policy, 54, 64, 27 * 64 - 3, 0, 64));
        assertEquals(0, refill(policy, 54, 64, 27 * 64 + 1, 0, 64));
        assertEquals(0, refill(policy, 54, 64, 0, 0, 0));
    }

    @Test
    void accountsForOtherLooseSlotsAndTheActualItemStackSize() {
        StoragePolicy policy = policy(StorageMode.MIXED, true);
        assertEquals(16, refill(policy, 27, 16, 10 * 16, 2, 27 * 16));
        assertEquals(1, refill(policy, 27, 1, 10, 2, 27));
        assertEquals(0, refill(policy, 27, 16, 0, 14, 27 * 16));
    }

    @Test
    void normalAndBoxOnlyModesDoNotUnpackTheirBoxes() {
        assertEquals(0, refill(policy(StorageMode.NORMAL, true), 54, 64, 0, 0, 1728));
        assertEquals(0, refill(policy(StorageMode.BOX_ONLY, true), 54, 64, 0, 0, 1728));
        assertEquals(0, refill(policy(StorageMode.MIXED, false), 54, 64, 0, 0, 1728));
    }

    @Test
    void savesAndShiftsTheSwitchAlongWithThePackingArea() {
        StoragePolicy policy = new StoragePolicy(StorageMode.MIXED, 50, false,
                new AreaBounds(1, 64, 1, 2, 64, 2), true, 27, null, true);
        StoragePolicy saved = new Gson().fromJson(new Gson().toJson(policy), StoragePolicy.class);
        assertEquals(policy, saved);
        assertTrue(saved.shift(2, -1).refillLoose());
        assertTrue(saved.shift(2, -1).refillLooseFullBoxes());
        assertEquals(new AreaBounds(3, 64, 0, 4, 64, 1), saved.shift(2, -1).packingArea());
    }

    @Test
    void debugGateAndSubSwitchControlPartialAndFullBoxUnpacking() {
        StoragePolicy off = new StoragePolicy(StorageMode.MIXED, 50, true, null, false, 27, null, false);
        StoragePolicy partialOnly = new StoragePolicy(StorageMode.MIXED, 50, true, null, true, 27, null, false);
        StoragePolicy withFull = new StoragePolicy(StorageMode.MIXED, 50, true, null, true, 27, null, true);

        assertFalse(StoragePackingPlanner.canUnpackBoxForRefill(partialOnly, false, false));
        assertFalse(StoragePackingPlanner.canUnpackBoxForRefill(withFull, true, false));
        assertFalse(StoragePackingPlanner.canUnpackBoxForRefill(off, false, true));

        assertTrue(StoragePackingPlanner.canUnpackBoxForRefill(partialOnly, false, true));
        assertFalse(StoragePackingPlanner.canUnpackBoxForRefill(partialOnly, true, true));

        assertTrue(StoragePackingPlanner.canUnpackBoxForRefill(withFull, false, true));
        assertTrue(StoragePackingPlanner.canUnpackBoxForRefill(withFull, true, true));
    }

    @Test
    void physicalRefillRespectsEmptySlotsRemainderReservationAndFullChests() {
        StoragePolicy policy = new StoragePolicy(StorageMode.MIXED, 50, true, null, true, 27, null, true);
        // Empty mixed chest with 51 red_sand carried partial box -> empties whole box.
        assertEquals(51, StoragePackingPlanner.physicalRefillCount(
                policy, 54, 64, 0, 0, 54, 0, 51, false, false));
        // Empty mixed chest with carried full box -> empties whole full box (27 stacks).
        assertEquals(27 * 64, StoragePackingPlanner.physicalRefillCount(
                policy, 54, 64, 0, 0, 54, 0, 27 * 64, false, false));
        // 54/54 full chest: existing full box cannot be emptied and leaves no slot for remainder -> 0.
        assertEquals(0, StoragePackingPlanner.physicalRefillCount(
                policy, 54, 64, 0, 0, 0, 0, 27 * 64, true, false));
        // 54/54 full chest: tiny existing partial box (30 items) fits into its own freed slot -> 30.
        assertEquals(30, StoragePackingPlanner.physicalRefillCount(
                policy, 54, 64, 0, 0, 0, 0, 30, true, false));
        // 54/54 full chest: carried box cannot fit any loose -> 0 (caller confirms full -> overflow).
        assertEquals(0, StoragePackingPlanner.physicalRefillCount(
                policy, 54, 64, 0, 0, 0, 0, 51, false, false));
        // 50 boxes + 4 empty slots: existing full box uses 4 empty slots and reserves 1 for remainder.
        assertEquals(4 * 64, StoragePackingPlanner.physicalRefillCount(
                policy, 54, 64, 0, 0, 4, 0, 27 * 64, true, false));
        // With external partial destination, existing full box can use all 4+1 freed slots.
        assertEquals(5 * 64, StoragePackingPlanner.physicalRefillCount(
                policy, 54, 64, 0, 0, 4, 0, 27 * 64, true, true));
        // Non-64 stack limit (16) and zero bulkStacks quota.
        assertEquals(4 * 16, StoragePackingPlanner.physicalRefillCount(
                policy, 54, 16, 0, 0, 4, 0, 27 * 16, true, false));
        StoragePolicy zeroQuota = new StoragePolicy(StorageMode.MIXED, 50, true, null, true, 0, null, true);
        assertEquals(0, StoragePackingPlanner.physicalRefillCount(
                zeroQuota, 54, 64, 0, 0, 54, 0, 51, false, false));
    }

    private static StoragePolicy policy(StorageMode mode, boolean enabled) {
        return new StoragePolicy(mode, 50, false, null, enabled);
    }

    private static int refill(StoragePolicy policy, int slots, int stackSize, int loose,
            int otherSlots, int available) {
        return StoragePackingPlanner.refillCount(policy, slots, stackSize, loose,
                otherSlots, available);
    }
}
