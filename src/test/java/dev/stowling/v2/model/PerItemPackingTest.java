package dev.stowling.v2.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import dev.stowling.v2.config.CategoryOptionsJson;
import org.junit.jupiter.api.Test;

class PerItemPackingTest {
    private static final StoragePolicy BASELINE =
            new StoragePolicy(StorageMode.MIXED, 50, true, null, true, 27, null);

    @Test
    void retainedStacksAreIndependentOfOtherItemsAndUseTheRealStackSize() {
        var zone = options("""
                {"recognitionMode":"container-item","storageMethod":"mixed",
                 "perItemPackingEnabled":true,"perItemPackingSelected":true}
                """);
        var policy = CategoryZoneOptions.classificationStoragePolicy(zone, zone, BASELINE, true);

        assertEquals(StorageMode.PER_ITEM_MIXED, policy.mode());
        assertTrue(policy.allowPartialBoxes());
        assertFalse(policy.refillLoose());
        for (int size : new int[]{16, 64}) {
            int limit = StoragePackingPlanner.looseLimit(policy, 54, size);
            assertEquals(3 * size, limit);
            assertEquals(2 * size, StoragePackingPlanner.perItemPackingAmount(
                    2 * size, 3 * size, limit));
            assertEquals(2 * size, StoragePackingPlanner.perItemPackingAmount(
                    0, 5 * size, limit));
            assertEquals(0, StoragePackingPlanner.perItemPackingAmount(
                    2 * size, size, limit));
            assertEquals(0, StoragePackingPlanner.perItemPackingAmount(
                    2 * size, 0, limit));
            assertEquals(size, StoragePackingPlanner.looseSpace(
                    policy, 54, size, 2L * size, 28, 30, 0));
            assertEquals(0, StoragePackingPlanner.looseSpace(
                    policy, 54, size, 2L * size, 52, 54, 0));
        }
    }

    @Test
    void keepsTheOriginalPolicyForDisabledZonesAndOtherClassificationConsumers() {
        var disabled = options("""
                {"storageMethod":"mixed","perItemPackingSelected":true,"perItemLooseStacks":5}
                """);
        var enabled = options("""
                {"storageMethod":"mixed","perItemPackingEnabled":true,
                 "perItemPackingSelected":true,"perItemLooseStacks":3}
                """);
        var oldOrIndependent = options("""
                {"storageMethod":"mixed"}
                """);

        assertSame(BASELINE, CategoryZoneOptions.classificationStoragePolicy(
                disabled, disabled, BASELINE, true));
        assertSame(BASELINE, CategoryZoneOptions.classificationStoragePolicy(
                oldOrIndependent, enabled, BASELINE, true));
        assertSame(BASELINE, CategoryZoneOptions.classificationStoragePolicy(
                enabled, enabled, BASELINE, false));
        assertSame(BASELINE, CategoryZoneOptions.classificationStoragePolicy(
                enabled, oldOrIndependent, BASELINE, true));
        assertEquals(5, CategoryZoneOptions.classificationStoragePolicy(
                enabled, disabled, BASELINE, true).looseSlots());
    }

    private static CategoryZoneOptions options(String raw) {
        var json = JsonParser.parseString(raw);
        CategoryOptionsJson.validate(json);
        return new Gson().fromJson(json, CategoryZoneOptions.class);
    }
}
