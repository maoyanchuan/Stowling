package dev.stowling.v2.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.scan.CategoryScanBlock;
import dev.stowling.v2.scan.CategoryScanDefinition;
import dev.stowling.v2.scan.CategoryScanEngine;
import dev.stowling.v2.scan.CategoryScanEngineTest;
import dev.stowling.v2.scan.CategoryScanSlice;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class CategoryScanPersistenceTest {
    @Test
    void displayContainerRolesAndAttachmentSlotsSurviveSaveReopenAndRevalidation()
            throws Exception {
        for (var world : List.of(CategoryScanEngineTest.displayedChestWorld(),
                CategoryScanEngineTest.pressurePlateWorld())) {
            var result = CategoryScanEngine.preview(world, CategoryScanEngineTest.OPTIONS);
            result = CategoryScanEngine.evaluate(world, result.scan(), CategoryScanEngineTest.OPTIONS);
            var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Scanned", result.bindings(),
                    null, CategoryScanEngineTest.OPTIONS, world.area(), result.scan());
            var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(),
                    List.of(), List.of(zone));
            var path = directory.resolve(zone.id() + ".json");
            Files.writeString(path, new Gson().toJson(config));
            var store = new ConfigStore(path);
            var first = store.read();
            store.save(first.revision(), first.config());
            var restored = new ConfigStore(path).read().config().categoryZones().getFirst();
            assertEquals(zone, restored);
            var refreshed = CategoryScanEngine.evaluate(world, restored.scan(),
                    CategoryScanEngineTest.OPTIONS);
            assertEquals(restored.scan().markerAnchors(), refreshed.scan().markerAnchors());
            assertEquals(restored.bindings(), refreshed.bindings());
            assertEquals(10, refreshed.bindings().size());
        }
    }

    @Test
    void saved405ScanMigratesWithFacilitiesSlotsAndVerifiedBindings() throws Exception {
        var world = CategoryScanEngineTest.roleWorld();
        var options = CategoryScanEngineTest.OPTIONS;
        var preview = CategoryScanEngine.preview(world, options);
        var confirmed = CategoryScanEngine.evaluate(world, preview.scan(), options);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Roles", confirmed.bindings(), null,
                options, world.area(), confirmed.scan());
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(), List.of(), List.of(zone));
        var path = directory.resolve("roles.json");
        var oldConfig = new Gson().toJsonTree(config).getAsJsonObject();
        oldConfig.getAsJsonArray("categoryZones").get(0).getAsJsonObject().getAsJsonObject("categoryOptions")
                .addProperty("scanRoleSlotRecognition", true);
        Files.writeString(path, oldConfig.toString());
        var store = new ConfigStore(path);
        var loaded = store.read();
        store.save(loaded.revision(), loaded.config());
        assertFalse(Files.readString(path).contains("scanRoleSlotRecognition"));
        var reopened = new ConfigStore(path).read().config().categoryZones().getFirst();
        assertEquals(zone, reopened);
        var resolved = dev.stowling.client.automation.MinecraftCategoryZoneResolverTest.resolveObserved(
                reopened, world, java.util.Set.of(dev.stowling.v2.category.CategoryMarkerSource.ITEM_FRAME));
        assertEquals(List.of(new BlockPosition(1, 1, 1)), resolved.categories().get("minecraft:calcite")
                .stream().map(dev.stowling.automation.ContainerTarget::position).toList());
        var json = new Gson().toJsonTree(confirmed.scan()).getAsJsonObject();
        var declaration = json.getAsJsonArray("facilities").get(0).getAsJsonObject();
        assertEquals(java.util.Set.of("position", "blockIds", "required"), declaration.keySet());
        declaration.addProperty("required", "true");
        assertThrows(V2ValidationException.class, () -> CategoryScanJson.validate(json));
    }

    @Test
    void retiredRefreshFlagIsReadOnlyAndTheNewModeIsValidatedOnDisk() throws Exception {
        var world = CategoryScanEngineTest.world(-1, -1);
        var options = CategoryScanEngineTest.OPTIONS;
        var preview = CategoryScanEngine.preview(world, options);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Markers", preview.bindings(),
                null, options, world.area(), preview.scan());
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(), List.of(), List.of(zone));
        var json = new Gson().toJsonTree(config).getAsJsonObject();
        var scan = json.getAsJsonArray("categoryZones").get(0).getAsJsonObject().getAsJsonObject("scan");
        scan.remove("markerRefreshMode");
        scan.addProperty("refreshMarkersWithTemplate", true);
        var path = directory.resolve("markers.json");
        Files.writeString(path, json.toString());
        var store = new ConfigStore(path);
        var old = store.read();
        assertEquals("manual", old.config().categoryZones().getFirst().scan().markerRefreshMode());
        store.save(old.revision(), old.config());
        assertFalse(Files.readString(path).contains("refreshMarkersWithTemplate"));
        assertEquals(zone, new ConfigStore(path).read().config().categoryZones().getFirst());
        scan.addProperty("markerRefreshMode", "automatic");
        Files.writeString(path, json.toString());
        assertThrows(V2ValidationException.class, store::read);
    }

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void savingAnOldScanDropsTheRetiredStationFlag(boolean oldValue) throws Exception {
        var world = CategoryScanEngineTest.world(-1, -1);
        var preview = CategoryScanEngine.preview(world, CategoryScanEngineTest.OPTIONS);
        var scanned = new CategoryZoneDefinition(UUID.randomUUID(), "Scanned", preview.bindings(),
                null, CategoryScanEngineTest.OPTIONS, world.area(), preview.scan());
        var binding = new CategoryBindingDefinition(UUID.randomUUID(), new AreaBounds(20, 65, 0, 20, 65, 0),
                new AreaBounds(20, 64, 0, 20, 64, 0), "DIRECT_BLOCK_ID");
        var manual = new CategoryZoneDefinition(UUID.randomUUID(), "Manual", List.of(binding));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(), List.of(),
                List.of(scanned, manual));
        var json = new Gson().toJsonTree(config).getAsJsonObject();
        json.getAsJsonArray("categoryZones").get(0).getAsJsonObject().getAsJsonObject("scan")
                .addProperty("preserveStationsOnRescan", oldValue);
        var path = directory.resolve("stations.json");
        Files.writeString(path, json.toString());

        var store = new ConfigStore(path);
        var loaded = store.read();
        assertEquals(config.categoryZones(), loaded.config().categoryZones());
        store.save(loaded.revision(), loaded.config());
        assertFalse(Files.readString(path).contains("preserveStationsOnRescan"));
        assertEquals(config.categoryZones(), new ConfigStore(path).read().config().categoryZones());
    }

    @Test
    void roundTripKeepsTheIndependentMotherAndNeverRecreatesAMissingMiddleSlice() throws Exception {
        var result = CategoryScanEngine.preview(CategoryScanEngineTest.world(2, 0),
                CategoryScanEngineTest.OPTIONS);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Scan", result.bindings(), null,
                CategoryScanEngineTest.OPTIONS, CategoryScanEngineTest.AREA, result.scan());
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(),
                List.of(), List.of(zone));
        var path = directory.resolve("scan.json");
        Files.writeString(path, new Gson().toJson(config));
        var store = new ConfigStore(path);
        var first = store.read();
        store.save(first.revision(), first.config());
        var restored = new ConfigStore(path).read().config().categoryZones().getFirst();
        assertEquals(zone, restored);
        assertEquals(1, restored.scan().templateIndex());
        assertEquals(List.of(1, 3, 4, 5, 6, 7, 8, 9), restored.bindings().stream()
                .map(binding -> binding.storageArea().minX()).toList());
        assertEquals(restored.bindings(), CategoryScanEngine.savedBindings(restored.scan()));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(booleans = {true, false})
    void roundTripPreservesSkippedTemplatesAlongsideLegacySlice(Boolean legacyFlag) throws Exception {
        var gson = new Gson();
        var options = CategoryScanEngineTest.OPTIONS;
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
                CategoryScanEngine.savedBindings(scan), null, options, area, scan);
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

    @Test
    void skippedTemplateIdsMustBeAnArrayOfAtMost256UuidStrings() {
        var result = CategoryScanEngine.preview(CategoryScanEngineTest.world(-1, -1),
                CategoryScanEngineTest.OPTIONS);
        var scan = new Gson().toJsonTree(result.scan()).getAsJsonObject();
        var slice = scan.getAsJsonArray("slices").get(0).getAsJsonObject();
        for (String invalid : List.of("{}", "[\"invalid\"]", "[1]", "[null]")) {
            slice.add("skippedTemplateIds", JsonParser.parseString(invalid));
            assertThrows(V2ValidationException.class, () -> CategoryScanJson.validate(scan));
        }
        var ids = new JsonArray();
        slice.add("skippedTemplateIds", ids);
        for (int i = 0; i < 256; i++) ids.add(new UUID(0, i).toString());
        CategoryScanJson.validate(scan);
        ids.add(new UUID(0, 256).toString());
        assertThrows(V2ValidationException.class, () -> CategoryScanJson.validate(scan));
    }

    @Test
    void forgedSliceStatusCannotDisagreeWithTheEffectiveBindingsOnLoad() throws Exception {
        var result = CategoryScanEngine.preview(CategoryScanEngineTest.world(2, -1),
                CategoryScanEngineTest.OPTIONS);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Scan", result.bindings(), null,
                CategoryScanEngineTest.OPTIONS, CategoryScanEngineTest.AREA, result.scan());
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(),
                List.of(), List.of(zone));
        var json = JsonParser.parseString(new Gson().toJson(config)).getAsJsonObject();
        json.getAsJsonArray("categoryZones").get(0).getAsJsonObject().getAsJsonObject("scan")
                .getAsJsonArray("slices").get(2).getAsJsonObject().addProperty("reason", "");
        var path = directory.resolve("invalid-scan.json");
        Files.writeString(path, json.toString());
        assertThrows(V2ValidationException.class, () -> new ConfigStore(path).read());
    }

    @Test
    void scanJsonRejectsUnknownFieldsFractionsNullCoordinatesAndStringBooleans() {
        var result = CategoryScanEngine.preview(CategoryScanEngineTest.world(-1, -1),
                CategoryScanEngineTest.OPTIONS);
        var source = JsonParser.parseString(new Gson().toJson(result.scan())).getAsJsonObject();
        CategoryScanJson.validate(source);
        for (String bad : List.of("unknown", "fraction", "null", "boolean")) {
            var value = source.deepCopy();
            switch (bad) {
                case "unknown" -> value.addProperty("unexpected", true);
                case "fraction" -> value.getAsJsonObject("area").addProperty("firstX", 0.5);
                case "null" -> value.getAsJsonObject("area").add("firstX", null);
                default -> value.getAsJsonArray("blocks").get(0).getAsJsonObject()
                        .addProperty("upper", "false");
            }
            assertThrows(V2ValidationException.class, () -> CategoryScanJson.validate(value));
        }
    }
}
