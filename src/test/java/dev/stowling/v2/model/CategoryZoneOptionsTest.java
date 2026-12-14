package dev.stowling.v2.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CategoryZoneOptionsTest {
    @Test
    void mixedOrderAndRatioSurviveSaveAndShift() {
        var gson = new com.google.gson.Gson();
        var options = gson.fromJson("""
                {"storageMethod":"mixed","bulkStacks":27,"bulkPercent":40,"arrangement":"fixed-box"}
                """, CategoryZoneOptions.class);
        var policy = options.storagePolicy(StoragePolicy.DEFAULT).shift(2, 3);
        assertTrue(policy.ordered() && policy.boxesFirst() && !policy.compact());
        assertEquals(10, StoragePackingPlanner.looseLimit(policy, 27, 1));
        assertEquals(21, StoragePackingPlanner.looseLimit(policy, 54, 1));
        assertEquals(policy, gson.fromJson(gson.toJson(policy), StoragePolicy.class));
        assertEquals("none", bulkOptions(27).storagePolicy(null).arrangement());
        assertThrows(IllegalArgumentException.class, () -> StoragePolicy.arrangementOrDefault("invalid"));
    }

    @Test
    void explicitMixedReservePacksOnlyTheTwoExcessItemsAndOneIncomingItem() {
        var previous = new StoragePolicy(StorageMode.MIXED, 50, false, null, false, 27, null);
        var policy = bulkOptions(27).storagePolicy(previous);
        assertTrue(policy.allowPartialBoxes());
        for (int size : List.of(16, 64)) {
            int reserve = StoragePackingPlanner.looseLimit(policy, 54, size);
            int loose = 27 * size + 2;
            int incoming = 1;
            int inside = 26 * size;
            int taken = StoragePackingPlanner.targetItemsForPacking(policy, incoming, loose,
                    reserve, inside, size);
            assertEquals(2, taken);
            assertEquals(27 * size, loose - taken);
            assertTrue(StoragePackingPlanner.canPack(policy.allowPartialBoxes(),
                    incoming + taken, inside, size));
            assertEquals(26 * size + 3, inside + incoming + taken);
            assertTrue(inside + incoming + taken < 27 * size);
            assertNull(policy.partialBoxDestinationRef());
        }
    }

    @Test
    void explicitMixedReserveAllowsANewPartialBoxWhenNoExistingBoxHasRoom() {
        var previous = new StoragePolicy(StorageMode.MIXED, 50, false, null, false, 27, null);
        var policy = bulkOptions(27).storagePolicy(previous);
        assertTrue(StoragePackingPlanner.shouldBringBox(policy, 1, 0, 64, 2, 0, 27 * 64 + 2));
        int taken = StoragePackingPlanner.targetItemsForPacking(policy, 1, 27 * 64 + 2,
                27 * 64, 0, 64);
        assertEquals(2, taken);
        assertTrue(StoragePackingPlanner.canPack(policy.allowPartialBoxes(), 1 + taken, 0, 64));
        assertEquals(27 * 64, 27 * 64 + 2 - taken);
    }

    @Test
    void bulkStacksControlMixedPackingAndKeepLegacyAllocationWithoutTheField() {
        var previous = new StoragePolicy(StorageMode.MIXED, 25, true, null, true, 4, null);
        for (int stacks : List.of(0, 9, 27, 54)) {
            var options = bulkOptions(stacks);
            var policy = options.storagePolicy(previous);
            assertEquals(stacks, policy.looseSlots());
            assertEquals(stacks * 64, StoragePackingPlanner.looseLimit(policy, 54, 64));
            assertEquals(Math.min(27, stacks) * 16,
                    StoragePackingPlanner.looseLimit(policy, 27, 16));
            assertEquals(previous.refillLoose(), policy.refillLoose());
            assertEquals(previous.allowPartialBoxes(), policy.allowPartialBoxes());
        }
        assertEquals(previous, bulkOptions(null).storagePolicy(previous));
        assertThrows(IllegalArgumentException.class, () -> bulkOptions(-1));
        assertThrows(IllegalArgumentException.class, () -> bulkOptions(55));
    }

    private static CategoryZoneOptions bulkOptions(Integer stacks) {
        return new CategoryZoneOptions("selection", "marker", "mixed", "inside-box", "",
                false, "", stacks);
    }

    @Test
    void mixedRefillSwitchesWriteEffectivePolicyAndPreserveLegacyNulls() {
        var previous = new StoragePolicy(StorageMode.MIXED, 50, true, null, true, 27, null, false);
        var enabledBoth = new CategoryZoneOptions("selection", "marker", "mixed", "inside-box", "",
                false, "", 27, false, List.of(), false, false, List.of(), "", true, true);
        var policyBoth = enabledBoth.storagePolicy(previous);
        assertTrue(policyBoth.refillLoose());
        assertTrue(policyBoth.refillLooseFullBoxes());

        var mainOffDraftOn = new CategoryZoneOptions("selection", "marker", "mixed", "inside-box", "",
                false, "", 27, false, List.of(), false, false, List.of(), "", false, true);
        var policyOff = mainOffDraftOn.storagePolicy(policyBoth);
        assertEquals(false, policyOff.refillLoose());
        assertEquals(false, policyOff.refillLooseFullBoxes());

        var nonMixedDraft = new CategoryZoneOptions("selection", "marker", "box", "inside-box", "",
                false, "", 27, false, List.of(), false, false, List.of(), "", true, true);
        var policyBox = nonMixedDraft.storagePolicy(policyBoth);
        assertEquals(false, policyBox.refillLoose());
        assertEquals(false, policyBox.refillLooseFullBoxes());
        assertTrue(nonMixedDraft.refillLoose());
        assertTrue(nonMixedDraft.refillLooseFullBoxes());
    }

    @Test
    void legacyStandingAreasRetainTheirFeetCoordinatesWithoutTheNewOption() {
        var point = new AreaBounds(0, 64, 0, 0, 64, 0);
        var standing = new AreaBounds(1, 65, 2, 2, 65, 2);
        var binding = new CategoryBindingDefinition(UUID.randomUUID(), point, point,
                "DIRECT_BLOCK_ID", List.of(), List.of(), standing);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Legacy", List.of(binding),
                null, new CategoryZoneOptions("single", "marker", "bulk", "inside-box", "", false, ""));
        assertEquals(binding, zone.bindings().getFirst());
    }

}
