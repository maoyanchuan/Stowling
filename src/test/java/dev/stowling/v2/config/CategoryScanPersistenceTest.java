package dev.stowling.v2.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.scan.CategoryScanBlock;
import dev.stowling.v2.scan.CategoryScanDefinition;
import dev.stowling.v2.scan.SavedCategoryLayout;
import dev.stowling.v2.scan.CategoryScanSlice;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class CategoryScanPersistenceTest {
    @TempDir Path directory;

    @ParameterizedTest
    @NullSource
    @ValueSource(booleans = {true, false})
    void roundTripPreservesSkippedTemplatesAlongsideLegacySlice(Boolean legacyFlag) throws Exception {
        var gson = new Gson();
        var options = new dev.stowling.v2.model.CategoryZoneOptions(
                "single", "marker", "bulk", "inside-box", "", false, "", 27);
        var area = new AreaBounds(0, 64, 0, 1, 65, 2);
        var templates = List.of(0, 2).stream().map(z -> new CategoryBindingDefinition(UUID.randomUUID(),
                new AreaBounds(0, 65, z, 0, 65, z), new AreaBounds(0, 64, z, 0, 64, z),
                "DIRECT_BLOCK_ID", List.of(), List.of(), null, null, false, "", true, options)).toList();
        var blocks = List.of(0, 2).stream().map(z -> new CategoryScanBlock(new BlockPosition(0, 64, z),
                "minecraft:barrel", "barrel", "east", null, 0, false)).toList();
        var slices = List.of(new CategoryScanSlice(0, new BlockPosition(0, 64, 0), ""),
                new CategoryScanSlice(1, new BlockPosition(1, 64, 0), "", List.of(templates.getLast().id())));
        var scan = new CategoryScanDefinition(area, "minecraft:overworld", "X", 1, 0, 2,
                templates, blocks, slices);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Partial scan",
                SavedCategoryLayout.savedBindings(scan), null, options, area, scan);
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(),
                List.of(), List.of(zone));
        var json = gson.toJsonTree(config).getAsJsonObject();
        var zoneJson = json.getAsJsonArray("categoryZones").get(0).getAsJsonObject();
        var scanJson = zoneJson.getAsJsonObject("scan");
        scanJson.getAsJsonArray("slices").get(0).getAsJsonObject().remove("skippedTemplateIds");
        CategoryScanJson.validate(scanJson);
        String key = "scanSkipEmptyMarkerGroups";
        if (legacyFlag != null) {
            zoneJson.getAsJsonObject("categoryOptions").addProperty(key, legacyFlag);
            for (var groups : List.of(zoneJson.getAsJsonArray("bindings"), scanJson.getAsJsonArray("templates"))) {
                for (var group : groups) {
                    group.getAsJsonObject().getAsJsonObject("categoryOptions").addProperty(key, legacyFlag);
                }
            }
        }

        var path = directory.resolve("partial-scan.json");
        Files.writeString(path, json.toString());
        var store = new ConfigStore(path);
        var saved = store.read();
        assertEquals(zone, saved.config().categoryZones().getFirst());
        store.save(saved.revision(), saved.config());
        assertFalse(Files.readString(path).contains(key));
        var restored = new ConfigStore(path).read().config().categoryZones().getFirst();
        assertEquals(zone, restored);
    }
    @org.junit.jupiter.api.Test
    void roundTripPreservesPlacementOptionsAndSingleWideSlice() {
        var options = new dev.stowling.v2.model.CategoryZoneOptions(
                "single", "container-item", "bulk", "inside-box", "", false, "", 27);
        var area = new AreaBounds(0, 64, 0, 1, 64, 0);
        var template = new CategoryBindingDefinition(UUID.randomUUID(),
                new AreaBounds(0, 64, 0, 0, 64, 0),
                new AreaBounds(0, 64, 0, 0, 64, 0),
                "MARKER_CONTAINER_CONTENTS", List.of(), List.of(), null, null, false, "", true,
                options);
        var block = new CategoryScanBlock(new BlockPosition(0, 64, 0),
                "minecraft:barrel", "barrel", "north", null, 0, false);
        var slices = List.of(new CategoryScanSlice(0, new BlockPosition(0, 64, 0), ""));
        var scan = new CategoryScanDefinition(area, "minecraft:overworld", "X", 2, 0, 1,
                List.of(template), List.of(block), slices, null, java.util.Map.of(),
                java.util.Map.of(), List.of(), List.of(), CategoryScanDefinition.MANUAL, true,
                4.5, true, new BlockPosition(2, 64, 0));
        var json = new Gson().toJsonTree(scan);
        CategoryScanJson.validate(json);
        var restored = new Gson().fromJson(json, CategoryScanDefinition.class);
        assertTrue(restored.autoStandingEnabled());
        assertEquals(4.5, restored.playerReach());
        assertTrue(restored.boxPlacementEnabled());
        assertEquals(new BlockPosition(2, 64, 0), restored.boxPlacementPosition());
        assertEquals(1, restored.sliceCount());
        var binding = SavedCategoryLayout.savedBindings(restored).getFirst();
        assertEquals(new AreaBounds(2, 64, 0, 2, 64, 0),
                binding.storagePolicy().packingArea());
    }

}
