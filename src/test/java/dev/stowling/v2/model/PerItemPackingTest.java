package dev.stowling.v2.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import dev.stowling.v2.config.CategoryOptionsJson;
import dev.stowling.v2.config.V2ValidationException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PerItemPackingTest {
    private static final StoragePolicy BASELINE =
            new StoragePolicy(StorageMode.MIXED, 50, true, null, true, 27, null);

    @Test
    void retainedStacksAreIndependentOfOtherItemsAndUseTheRealStackSize() {
        var zone = options("""
                {"recognitionMode":"container-item","storageMethod":"per-item"}
                """);
        var policy = zone.storagePolicy(BASELINE);

        assertEquals(StorageMode.PER_ITEM_MIXED, policy.mode());
        assertEquals(3, policy.looseSlots());
        assertTrue(policy.allowPartialBoxes());
        assertFalse(policy.refillLoose());
        assertEquals(policy, CategoryZoneOptions.classificationStoragePolicy(
                zone, zone, policy, true));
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
    void isolatesUnstackableZonesNonClassificationConsumersAndOtherBindings() {
        var perItem = options("""
                {"storageMethod":"per-item","perItemLooseStacks":5}
                """);
        var unstackable = options("""
                {"recognitionMode":"unstackable","storageMethod":"per-item","perItemLooseStacks":5}
                """);
        var mixed = options("""
                {"storageMethod":"mixed"}
                """);
        var perItemPolicy = perItem.storagePolicy(BASELINE);

        assertEquals(StorageMode.PER_ITEM_MIXED, perItemPolicy.mode());
        assertEquals(5, perItemPolicy.looseSlots());
        assertEquals(StorageMode.NORMAL, CategoryZoneOptions.classificationStoragePolicy(
                perItem, perItem, perItemPolicy, false).mode());
        assertEquals(StorageMode.NORMAL, CategoryZoneOptions.classificationStoragePolicy(
                unstackable, unstackable, perItemPolicy, true).mode());
        assertSame(BASELINE, CategoryZoneOptions.classificationStoragePolicy(
                perItem, mixed, BASELINE, true));
        assertEquals(5, CategoryZoneOptions.classificationStoragePolicy(
                mixed, perItem, BASELINE, true).looseSlots());
        var binding = new CategoryBindingDefinition(
                UUID.randomUUID(),
                new AreaBounds(0, 64, 0, 0, 64, 0),
                new AreaBounds(0, 64, 1, 0, 64, 1),
                "DIRECT_BLOCK_ID", List.of(), List.of(), null, perItemPolicy);
        assertEquals(StorageMode.PER_ITEM_MIXED, binding.storagePolicy().mode());
    }

    @Test
    void migratesLegacyPerItemFlagsOnLoadAndRejectsRetiredFieldsInStrictValidation() {
        var enabledZone = JsonParser.parseString("""
                {
                  "categoryOptions":{"storageMethod":"mixed","perItemPackingEnabled":true,
                    "perItemPackingSelected":true,"perItemLooseStacks":4},
                  "bindings":[
                    {"optionsEnabled":true,"categoryOptions":{"storageMethod":"bulk",
                      "perItemPackingSelected":true,"perItemLooseStacks":6}},
                    {"optionsEnabled":true,"categoryOptions":{"storageMethod":"box",
                      "perItemPackingSelected":false}}
                  ]
                }
                """).getAsJsonObject();
        CategoryOptionsJson.migrateLegacyPerItem(enabledZone);
        CategoryOptionsJson.validate(enabledZone.get("categoryOptions"));
        assertEquals("per-item",
                enabledZone.getAsJsonObject("categoryOptions").get("storageMethod").getAsString());
        assertFalse(enabledZone.getAsJsonObject("categoryOptions").has("perItemPackingEnabled"));
        assertFalse(enabledZone.getAsJsonObject("categoryOptions").has("perItemPackingSelected"));
        var bindings = enabledZone.getAsJsonArray("bindings");
        assertEquals("per-item", bindings.get(0).getAsJsonObject()
                .getAsJsonObject("categoryOptions").get("storageMethod").getAsString());
        assertEquals("box", bindings.get(1).getAsJsonObject()
                .getAsJsonObject("categoryOptions").get("storageMethod").getAsString());

        var disabledZone = JsonParser.parseString("""
                {
                  "categoryOptions":{"storageMethod":"mixed","perItemPackingEnabled":false,
                    "perItemPackingSelected":true,"perItemLooseStacks":5},
                  "bindings":[]
                }
                """).getAsJsonObject();
        CategoryOptionsJson.migrateLegacyPerItem(disabledZone);
        CategoryOptionsJson.validate(disabledZone.get("categoryOptions"));
        assertEquals("mixed",
                disabledZone.getAsJsonObject("categoryOptions").get("storageMethod").getAsString());

        assertThrows(V2ValidationException.class, () -> CategoryOptionsJson.validate(
                JsonParser.parseString("""
                        {"storageMethod":"mixed","perItemPackingEnabled":true}
                        """)));
        assertThrows(V2ValidationException.class, () -> CategoryOptionsJson.validate(
                JsonParser.parseString("""
                        {"storageMethod":"mixed","perItemPackingSelected":true}
                        """)));
    }

    private static CategoryZoneOptions options(String raw) {
        var json = JsonParser.parseString(raw);
        CategoryOptionsJson.validate(json);
        return new Gson().fromJson(json, CategoryZoneOptions.class);
    }
}
