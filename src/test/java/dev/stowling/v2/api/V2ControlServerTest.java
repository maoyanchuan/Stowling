package dev.stowling.v2.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.stowling.domain.BlockPosition;
import dev.stowling.inventory.WarehouseInventory;
import dev.stowling.v2.category.CategoryRuleRegistry;
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.config.StartupConfiguration;
import dev.stowling.v2.control.V2ControlService;
import dev.stowling.v2.control.V2ControlServiceImpl;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.CoordinateCatalog;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class V2ControlServerTest {
    @Test
    void servesPagedInventoryAndOnlyTheRequestedLocations() throws Exception {
        var store = new ConfigStore(directory.resolve("views.json"));
        store.loadOrReset();
        var items = java.util.stream.IntStream.rangeClosed(1, 51).mapToObj(i ->
                new WarehouseInventory.Entry("test:" + i, "test:" + i, "物品" + i, i, 0, 64)).toList();
        var box = new WarehouseInventory.Container("box", "箱子", "world",
                List.of(new BlockPosition(12, 34, 56)), java.time.Instant.EPOCH,
                54, 51, 0, 0, 0, items);
        var service = new V2ControlServiceImpl(store, List::of, new dev.stowling.v2.config.StorageSettingsStore(),
                force -> new WarehouseInventory("READY", "", "world", java.time.Instant.EPOCH,
                        List.of(box), List.of()));
        try (var fixture = new Fixture(service)) {
            String header = "X-Stowling-View";
            String path = "/v1/warehouse-inventory";
            var first = object(fixture.send(path, "GET", null, header, "inventory:::0:"));
            assertEquals(51, first.get("count").getAsInt());
            assertEquals(50, first.getAsJsonArray("rows").size());
            assertFalse(first.has("containers"));
            var last = object(fixture.send(path, "GET", null, header, "inventory:::1:"));
            assertEquals(1, last.getAsJsonArray("rows").size());
            assertEquals("test:1", last.getAsJsonArray("rows").get(0).getAsJsonObject().get("key").getAsString());
            var details = object(fixture.send(path, "GET", null, header, "inventory:::1:test%3A1"));
            assertEquals(1, details.getAsJsonArray("locations").size());
            assertEquals(1, details.getAsJsonArray("locations").get(0).getAsJsonObject().get("loose").getAsInt());
            assertTrue(object(fixture.send(path, "GET", null)).has("containers"));
            var versions = object(fixture.send("/v1/sync-versions", "GET", null, header, "storage"));
            assertEquals(java.util.Set.of("warehouse", "auth"), versions.getAsJsonObject("versions").keySet());
        }
    }

    @Test
    void syncPollingSkipsInventoryAndWarehouseQueryOnlyAcceptsOneBoolean() throws Exception {
        var store = new ConfigStore(directory.resolve("stowling.json"));
        store.loadOrReset();
        var flags = new java.util.ArrayList<Boolean>();
        var service = new V2ControlServiceImpl(store, () -> { throw new AssertionError("inventory traversal"); }, new dev.stowling.v2.config.StorageSettingsStore(),
                force -> {
                    flags.add(force);
                    return new dev.stowling.inventory.WarehouseInventory("READY", "", "", java.time.Instant.EPOCH,
                            List.of(), List.of());
                });
        try (var fixture = new Fixture(service)) {
            var path = "/v1/warehouse-inventory";
            var sync = "/v1/sync-versions";
            var initial = fixture.send(sync, "GET", null);
            assertEquals(200, initial.statusCode());
            assertEquals(initial.body(), fixture.send(sync, "GET", null).body());
            assertTrue(flags.isEmpty());
            var before = service.coordinateDirectory();
            org.junit.jupiter.api.Assertions.assertSame(before, service.coordinateDirectory());
            assertEquals(201, fixture.send("/v1/coordinates", "POST", "{\"name\":\"New\",\"x\":0,\"y\":70,\"z\":0}").statusCode());
            assertEquals(1, service.coordinateDirectory().coordinates().size());
            var updated = JsonParser.parseString(fixture.send(sync, "GET", null).body()).getAsJsonObject()
                    .getAsJsonObject("versions");
            var original = JsonParser.parseString(initial.body()).getAsJsonObject().getAsJsonObject("versions");
            for (String field : List.of("config", "warehouse")) {
                assertTrue(updated.get(field).getAsLong() > original.get(field).getAsLong());
            }
            for (var suffix : List.of("", "?force=false", "?force=true")) {
                assertEquals(200, fixture.send(path + suffix, "GET", null).statusCode());
            }
            for (var suffix : List.of("?force=1", "?force=true&force=false", "?other=true")) {
                assertEquals(400, fixture.send(path + suffix, "GET", null).statusCode());
            }
            assertEquals(400, fixture.send(sync + "?force=true", "GET", null).statusCode());
            assertEquals(List.of(false, false, true), flags);
        }
    }

    @Test
    void placementOptionRoundTripsPerInstanceAndDefaultsOff() throws Exception {
        String kind = "CLASSIFICATION";
        String field = "packingRecoveryStandBeforePlaceEnabled";
        var file = directory.resolve("task-options.json");
        var store = new ConfigStore(file);
        var point = new CoordinatePoint(UUID.randomUUID(), "Drops", 0, 64, 0);
        var cache = new RegionDefinition(UUID.randomUUID(), "Cache", 0, 64, 0, 1, 64, 0);
        var markers = new AreaBounds(4, 64, 0, 4, 64, 0);
        var storage = new AreaBounds(4, 64, 1, 4, 64, 1);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Storage", List.of(
                new CategoryBindingDefinition(UUID.randomUUID(), markers, storage, "DIRECT_BLOCK_ID")));
        store.save(store.loadOrReset().revision(), new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(point), List.of(), List.of(cache), List.of(zone)));
        var service = new V2ControlServiceImpl(store, List::of);
        String endpoint = "/v1/auto-classify-tasks";
        var body = JsonParser.parseString("""
                {"kind":"%s","detection":{"coordinateRef":"coordinate:%s"},
                 "cacheLocationRef":"region:%s","classificationAreas":[{"categoryZoneRef":"category-zone:%s"}]}
                """.formatted(kind, point.id(), cache.id(), zone.id())).getAsJsonObject();
        try (var fixture = new Fixture(service)) {
            body.addProperty(field, "true");
            assertEquals(400, fixture.send(endpoint, "POST", body.toString()).statusCode());
            body.addProperty(field, true);
            var first = fixture.send(endpoint, "POST", body.toString());
            assertEquals(201, first.statusCode(), first.body());
            var enabled = object(first).getAsJsonObject("item");
            assertTrue(enabled.get(field).getAsBoolean());
            String path = endpoint + "/" + enabled.get("id").getAsString();

            body.remove(field);
            var second = fixture.send(endpoint, "POST", body.toString());
            assertEquals(201, second.statusCode(), second.body());
            assertFalse(object(second).getAsJsonObject("item").get(field).getAsBoolean());
            var disk = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            disk.getAsJsonArray("autoClassifyTasks").get(1).getAsJsonObject().remove(field);
            Files.writeString(file, disk.toString());
            var listed = object(fixture.send(endpoint, "GET", null));
            var items = listed.getAsJsonArray("items");
            assertEquals(2, items.size());
            for (var entry : items) {
                var item = entry.getAsJsonObject();
                assertEquals(enabled.get("id").equals(item.get("id")), item.get(field).getAsBoolean());
            }
            body.add("revision", listed.get("revision"));
            var retained = fixture.send(path, "PUT", body.toString());
            assertEquals(200, retained.statusCode(), retained.body());
            assertTrue(object(retained).getAsJsonObject("item").get(field).getAsBoolean());
            body.add("revision", object(retained).get("revision"));
            body.addProperty(field, false);
            var disabled = fixture.send(path, "PUT", body.toString());
            assertEquals(200, disabled.statusCode(), disabled.body());
            assertFalse(object(disabled).getAsJsonObject("item").get(field).getAsBoolean());
            assertTrue(new ConfigStore(file).read().config().autoClassifyTasks().stream()
                    .noneMatch(task -> task.packingRecoveryStandBeforePlaceEnabled()));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"pickupFullInventoryOpenFallbackEnabled",
            "pickupCacheOpenHandReselectEnabled"})
    void autoTaskApiRejectsRetiredPickupOpenFieldAndOmitsItFromResponses(String field) throws Exception {
        var file = directory.resolve("pickup-open-api.json");
        var store = new ConfigStore(file);
        var point = new CoordinatePoint(UUID.randomUUID(), "Drops", 0, 64, 0);
        var cache = new RegionDefinition(UUID.randomUUID(), "Cache", 0, 64, 0, 1, 64, 0);
        var markers = new AreaBounds(4, 64, 0, 4, 64, 0);
        var storage = new AreaBounds(4, 64, 1, 4, 64, 1);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Storage", List.of(
                new CategoryBindingDefinition(UUID.randomUUID(), markers, storage, "DIRECT_BLOCK_ID")));
        store.save(store.loadOrReset().revision(), new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(point), List.of(), List.of(cache), List.of(zone)));
        var service = new V2ControlServiceImpl(store, List::of);
        String endpoint = "/v1/auto-classify-tasks";
        try (var fixture = new Fixture(service)) {
            for (String kind : List.of("PICKUP", "CLASSIFICATION")) {
                var body = JsonParser.parseString("""
                        {"kind":"%s","detection":{"coordinateRef":"coordinate:%s"},
                         "cacheLocationRef":"region:%s","classificationAreas":[{"categoryZoneRef":"category-zone:%s"}]}
                        """.formatted(kind, point.id(), cache.id(), zone.id())).getAsJsonObject();
                body.addProperty(field, true);
                var rejectedCreate = fixture.send(endpoint, "POST", body.toString());
                assertEquals(400, rejectedCreate.statusCode());
                assertTrue(rejectedCreate.body().contains("unknown JSON field"), rejectedCreate.body());
                body.remove(field);
                var created = fixture.send(endpoint, "POST", body.toString());
                assertEquals(201, created.statusCode(), created.body());
                var response = object(created);
                var item = response.getAsJsonObject("item");
                String path = endpoint + "/" + item.get("id").getAsString();
                assertFalse(created.body().contains(field));
                body.add("revision", response.get("revision"));
                body.addProperty("name", kind + " updated");
                body.addProperty(field, false);
                var rejectedUpdate = fixture.send(path, "PUT", body.toString());
                assertEquals(400, rejectedUpdate.statusCode());
                assertTrue(rejectedUpdate.body().contains("unknown JSON field"), rejectedUpdate.body());
                body.remove(field);
                var updated = fixture.send(path, "PUT", body.toString());
                assertEquals(200, updated.statusCode(), updated.body());
                assertEquals(kind + " updated", object(updated).getAsJsonObject("item").get("name").getAsString());
                assertFalse(updated.body().contains(field));
            }
            var listed = fixture.send(endpoint, "GET", null);
            assertEquals(200, listed.statusCode(), listed.body());
            assertFalse(listed.body().contains(field));
        }
    }

    @Test
    void creatingAndUpdatingCacheRefreshDiscardTheRetiredFoodPauseParameter() throws Exception {
        var file = directory.resolve("refresh.json");
        var store = new ConfigStore(file);
        var region = new RegionDefinition(UUID.randomUUID(), "Cache", 0, 64, 0, 2, 64, 2);
        store.save(store.loadOrReset().revision(), new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(), List.of(), List.of(region)));
        var service = new V2ControlServiceImpl(store, List::of);
        try (var fixture = new Fixture(service)) {
            var request = JsonParser.parseString("""
                    {"steps":[{"moduleId":"REFRESH_CONTAINER_CACHE","parameters":{
                      "targetRef":"region:%s","foodPauseResumeEnabled":"true"}}]}
                    """.formatted(region.id())).getAsJsonObject();
            var created = fixture.send("/v1/tasks", "POST", request.toString());
            assertEquals(201, created.statusCode(), created.body());
            assertFalse(Files.readString(file).contains("foodPauseResumeEnabled"));

            var task = object(created);
            request.add("revision", task.get("revision"));
            request.getAsJsonArray("steps").get(0).getAsJsonObject().getAsJsonObject("parameters")
                    .addProperty("multiAreaEnabled", "true");
            var updated = fixture.send("/v1/tasks/" + task.get("taskId").getAsString(), "PUT",
                    request.toString());
            assertEquals(200, updated.statusCode(), updated.body());
            assertFalse(Files.readString(file).contains("foodPauseResumeEnabled"));
            assertEquals(Map.of("targetRef", "region:" + region.id(), "multiAreaEnabled", "true"),
                    store.read().config().tasks().getFirst().steps().getFirst().parameters());
        }
    }

    @Test
    void savesMergedClassificationBaselineThroughApi() throws Exception {
        Path file = directory.resolve("unstackable-zone.json");
        var store = new ConfigStore(file);
        var source = new RegionDefinition(UUID.randomUUID(), "Source", 100, 64, 0, 101, 64, 0);
        var overflow = new RegionDefinition(UUID.randomUUID(), "Overflow", 110, 64, 0, 111, 64, 0);
        store.save(store.loadOrReset().revision(), new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(), List.of(), List.of(source, overflow), List.of()));
        var service = new V2ControlServiceImpl(store, List::of);
        try (var fixture = new Fixture(service)) {
            var payload = JsonParser.parseString(categoryZone("Equipment")).getAsJsonObject();
            var options = new JsonObject();
            options.addProperty("scopeMode", "selection");
            options.addProperty("recognitionMode", "unstackable");
            options.addProperty("unstackableOverflowRef", "region:" + overflow.id());
            payload.add("categoryOptions", options);
            var created = fixture.send("/v1/category-zones", "POST", payload.toString());
            assertEquals(201, created.statusCode());
            var zone = object(created).getAsJsonArray("categoryZones").get(0).getAsJsonObject();
            assertEquals("region:" + overflow.id(), zone.getAsJsonObject("categoryOptions")
                    .get("unstackableOverflowRef").getAsString());
            assertEquals("UNSTACKABLE_ITEMS", zone.getAsJsonArray("bindings").get(0)
                    .getAsJsonObject().get("ruleId").getAsString());
            var task = new JsonObject();
            task.addProperty("name", "Equipment sorting");
            task.addProperty("sourceBoxPreprocessingEnabled", true);
            task.addProperty("kind", "CLASSIFICATION");
            task.addProperty("cacheLocationRef", "region:" + source.id());
            task.addProperty("collectionPriority", "NORMAL");
            task.add("classificationAreas", JsonParser.parseString(
                    "[{\"categoryZoneRef\":\"category-zone:" + zone.get("id").getAsString()
                            + "\"}]"));
            var saved = fixture.send("/v1/auto-classify-tasks", "POST", task.toString());
            assertEquals(201, saved.statusCode());
            var item = object(saved).getAsJsonObject("item");
            assertTrue(item.get("sourceBoxPreprocessingEnabled").getAsBoolean());
            assertFalse(item.has("unstackableZoneRoutingEnabled"));
            assertFalse(item.has("foodPauseResumeEnabled"));
            assertFalse(item.has("continuousContainerAccessEnabled"));
            assertFalse(item.has("standingRangeEnabled"));
            assertFalse(item.has("shulkerRecoveryStandingRangeEnabled"));
            assertFalse(item.has("shulkerSiteRecoveryCheckEnabled"));
            assertFalse(item.has("classificationOnDemandHandEnabled"));
            assertFalse(item.has("tightContainerApproachEnabled"));
            assertFalse(item.has("mixedLooseRefillEnabled"));
            assertFalse(item.has("namedUnstackablesEnabled"));
            assertFalse(item.has("avoidEntitiesOnShulkerPlacement"));
            assertFalse(item.has("protectOnlyNamedLooseItems"));
            var patch = new JsonObject();
            patch.add("revision", object(saved).get("revision"));
            patch.addProperty("name", "Renamed classification");
            patch.add("cacheLocationRef", item.get("cacheLocationRef"));
            patch.add("classificationAreas", item.get("classificationAreas"));
            String taskPath = "/v1/auto-classify-tasks/" + item.get("id").getAsString();
            var updated = fixture.send(taskPath, "PUT", patch.toString());
            assertEquals(200, updated.statusCode());
            assertTrue(object(updated).getAsJsonObject("item").get("sourceBoxPreprocessingEnabled").getAsBoolean());
            assertFalse(object(updated).getAsJsonObject("item").has("shulkerSiteRecoveryCheckEnabled"));
            assertFalse(object(updated).getAsJsonObject("item").has("classificationOnDemandHandEnabled"));
            assertFalse(object(updated).getAsJsonObject("item").has("protectOnlyNamedLooseItems"));
            assertFalse(object(updated).getAsJsonObject("item")
                    .has("continuousContainerAccessEnabled"));
            assertFalse(object(updated).getAsJsonObject("item")
                    .has("tightContainerApproachEnabled"));
            assertFalse(object(updated).getAsJsonObject("item")
                    .has("mixedLooseRefillEnabled"));
            patch.add("revision", object(updated).get("revision"));
            for (boolean retired : List.of(false, true)) {
                patch.addProperty("shulkerSiteRecoveryCheckEnabled", retired);
                assertEquals(400, fixture.send(taskPath, "PUT", patch.toString()).statusCode());
                for (String field : List.of("continuousContainerAccessEnabled",
                        "standingRangeEnabled", "shulkerRecoveryStandingRangeEnabled",
                        "shulkerSiteRecoveryCheckEnabled", "tightContainerApproachEnabled",
                        "classificationOnDemandHandEnabled", "mixedLooseRefillEnabled", "namedUnstackablesEnabled",
                        "avoidEntitiesOnShulkerPlacement", "protectOnlyNamedLooseItems")) {
                    task.addProperty(field, retired);
                    assertEquals(400, fixture.send("/v1/auto-classify-tasks", "POST",
                            task.toString()).statusCode());
                    task.remove(field);
                }
            }
            var revision = new JsonObject();
            revision.add("revision", object(updated).get("revision"));
            var rejected = fixture.send(taskPath + "/start", "POST", revision.toString());
            assertEquals(409, rejected.statusCode());
            assertTrue(rejected.body().contains("尚未接入"));
            var reopened = new ConfigStore(file).read().config();
            assertTrue(reopened.autoClassifyTasks().getFirst().sourceBoxPreprocessingEnabled());
            assertEquals(List.of("CLASSIFY_ITEMS"),
                    reopened.tasks().getFirst().steps().stream().map(step -> step.moduleId()).toList());
        }
    }

    @Test
    void autoEatAcceptsOneSavedZoneAndRejectsConflictingOrUnknownSources() throws Exception {
        try (var fixture = fixture()) {
            var created = fixture.send("/v1/category-zones", "POST", categoryZone("Food"));
            var zone = object(created).getAsJsonArray("categoryZones").get(0).getAsJsonObject();
            String path = "/v1/auto-eat-tasks";
            var payload = new JsonObject();
            payload.add("revision", object(fixture.send(path, "GET", null)).get("revision"));
            payload.addProperty("foodItemId", "minecraft:bread");
            payload.addProperty("foodLevelThreshold", 14);
            payload.addProperty("intervalSeconds", 4);
            payload.addProperty("categoryZoneId", UUID.randomUUID().toString());
            assertEquals(400, fixture.send(path, "POST", payload.toString()).statusCode());
            payload.add("categoryZoneId", zone.get("id"));
            payload.addProperty("coordinateId", UUID.randomUUID().toString());
            assertEquals(400, fixture.send(path, "POST", payload.toString()).statusCode());
            payload.remove("coordinateId");
            var saved = fixture.send(path, "POST", payload.toString());
            assertEquals(201, saved.statusCode(), saved.body());
            var settings = object(fixture.send(path, "GET", null)).getAsJsonArray("items")
                    .get(0).getAsJsonObject().getAsJsonObject("settings");
            assertEquals(zone.get("id"), settings.get("categoryZoneId"));
            assertEquals("category-zone:" + zone.get("id").getAsString(), settings.get("sourceRef").getAsString());
            assertTrue(settings.get("coordinateId").isJsonNull());
            assertTrue(settings.get("autoRefill").getAsBoolean());
        }
    }

    @Test
    void autoEatSourceRefRoundTripsAndRejectsInvalidOrConflictingSelections() throws Exception {
        var store = new ConfigStore(directory.resolve("food-sources.json"));
        var point = new CoordinatePoint(UUID.randomUUID(), "面包箱", 3, 64, 7);
        var region = new RegionDefinition(UUID.randomUUID(), "食物区", 3, 64, 7, 5, 64, 7);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "分类", List.of(
                new CategoryBindingDefinition(UUID.randomUUID(), new AreaBounds(3, 65, 7, 5, 65, 7),
                        new AreaBounds(3, 64, 7, 5, 64, 7), "DIRECT_BLOCK_ID")));
        UUID warehouse = UUID.randomUUID(), folder = UUID.randomUUID();
        String area = "region:" + region.id();
        var catalog = CoordinateCatalog.EMPTY.editWarehouse(warehouse, "粮仓", List.of(area))
                .editFolder(folder, "补给").move("warehouse:" + warehouse, folder);
        var saved = store.save(store.loadOrReset().revision(), new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(point), List.of(), List.of(region), List.of(zone)).withCoordinateCatalog(catalog));
        var service = new V2ControlServiceImpl(store, List::of);
        try (var fixture = new Fixture(service)) {
            String path = "/v1/auto-eat-tasks";
            var payload = new JsonObject();
            payload.addProperty("revision", saved.revision());
            payload.addProperty("foodItemId", "minecraft:bread");
            payload.addProperty("foodLevelThreshold", 14);
            payload.addProperty("intervalSeconds", 4);
            payload.addProperty("coordinateId", point.id().toString());
            var created = fixture.send(path, "POST", payload.toString());
            assertEquals(201, created.statusCode(), created.body());
            var response = object(created);
            String edit = path + "/" + response.get("taskId").getAsString();
            var settings = response.getAsJsonArray("items").get(0).getAsJsonObject().getAsJsonObject("settings");
            assertEquals("coordinate:" + point.id(), settings.get("sourceRef").getAsString());
            payload.add("revision", response.get("revision"));
            payload.addProperty("sourceRef", area);
            assertEquals(400, fixture.send(edit, "PUT", payload.toString()).statusCode());
            payload.remove("coordinateId");
            for (var invalid : List.of("", "region:abc", "output:storage", "task:" + point.id(),
                    "region:" + point.id(), "warehouse:" + point.id(), "folder:" + point.id())) {
                payload.addProperty("sourceRef", invalid);
                assertEquals(400, fixture.send(edit, "PUT", payload.toString()).statusCode(), invalid);
            }
            payload.addProperty("sourceRef", 3);
            assertEquals(400, fixture.send(edit, "PUT", payload.toString()).statusCode());
            payload.addProperty("sourceRef", "warehouse:" + point.id());
            payload.addProperty("autoRefill", false);
            assertEquals(400, fixture.send(edit, "PUT", payload.toString()).statusCode());
            payload.remove("autoRefill");
            for (String ref : List.of("coordinate:" + point.id(), "category-zone:" + zone.id(),
                    area, "warehouse:" + warehouse, "folder:" + folder)) {
                payload.addProperty("sourceRef", ref);
                var updated = fixture.send(edit, "PUT", payload.toString());
                assertEquals(200, updated.statusCode(), updated.body());
                response = object(fixture.send(path, "GET", null));
                payload.add("revision", response.get("revision"));
                settings = response.getAsJsonArray("items").get(0).getAsJsonObject().getAsJsonObject("settings");
                assertEquals(ref, settings.get("sourceRef").getAsString());
                assertTrue(settings.get("autoRefill").getAsBoolean());
                if (ref.startsWith("coordinate:")) assertEquals(point.id().toString(), settings.get("coordinateId").getAsString());
                else assertTrue(settings.get("coordinateId").isJsonNull());
                if (ref.startsWith("category-zone:")) assertEquals(zone.id().toString(), settings.get("categoryZoneId").getAsString());
                else assertTrue(settings.get("categoryZoneId").isJsonNull());
                assertEquals(ref, store.read().config().tasks().getFirst().steps().getFirst().parameters().get("targetRef"));
            }
            payload.addProperty("autoRefill", false);
            var paused = fixture.send(edit, "PUT", payload.toString());
            assertEquals(200, paused.statusCode(), paused.body());
            settings = object(paused).getAsJsonArray("items").get(0).getAsJsonObject().getAsJsonObject("settings");
            assertFalse(settings.get("autoRefill").getAsBoolean());
            assertEquals("folder:" + folder, settings.get("sourceRef").getAsString());
            assertFalse(store.read().config().tasks().getFirst().steps().getFirst().parameters().containsKey("targetRef"));
        }
    }

    @Test
    void acceptsAutoEatPriorityAndRefillOptionsAndRejectsInvalidValues() throws Exception {
        try (var fixture = fixture()) {
            var response = object(fixture.send("/v1/auto-eat-tasks", "GET", null));
            var payload = new JsonObject();
            payload.add("revision", response.get("revision"));
            payload.addProperty("foodItemId", "minecraft:bread");
            payload.addProperty("foodLevelThreshold", 16);
            payload.addProperty("intervalSeconds", 3);
            payload.addProperty("priority", "NORMAL");
            payload.addProperty("special", false);
            payload.addProperty("autoRefill", false);
            payload.addProperty("refillCount", 23);
            var created = fixture.send("/v1/auto-eat-tasks", "POST", payload.toString());
            assertEquals(201, created.statusCode());
            response = object(created);
            assertFalse(response.getAsJsonArray("items").get(0).getAsJsonObject()
                    .getAsJsonObject("settings").has("worldUseGuardEnabled"));
            var settings = response.getAsJsonArray("items").get(0).getAsJsonObject()
                    .getAsJsonObject("settings");
            assertEquals("NORMAL", settings.get("priority").getAsString());
            assertEquals(23, settings.get("refillCount").getAsInt());
            assertFalse(settings.get("special").getAsBoolean());
            assertFalse(settings.get("autoRefill").getAsBoolean());
            assertFalse(settings.has("preferInventory"));
            assertFalse(settings.has("storageExperiments"));
            payload.add("revision", response.get("revision"));
            for (String field : List.of("intervalSeconds", "foodLevelThreshold", "refillCount")) {
                var invalid = payload.deepCopy();
                invalid.addProperty(field, 1.5);
                assertEquals(400, fixture.send("/v1/auto-eat-tasks", "POST", invalid.toString()).statusCode());
            }
            for (int count : List.of(0, 2305)) {
                payload.addProperty("refillCount", count);
                assertEquals(400, fixture.send("/v1/auto-eat-tasks", "POST",
                        payload.toString()).statusCode());
            }
            payload.addProperty("refillCount", 23);
            payload.addProperty("autoRefill", true);
            assertEquals(400, fixture.send("/v1/auto-eat-tasks", "POST",
                    payload.toString()).statusCode());
            payload.addProperty("coordinateId", UUID.randomUUID().toString());
            assertEquals(400, fixture.send("/v1/auto-eat-tasks", "POST", payload.toString()).statusCode());
            payload.addProperty("autoRefill", false);
            payload.addProperty("priority", "INVALID");
            assertEquals(400, fixture.send("/v1/auto-eat-tasks", "POST",
                    payload.toString()).statusCode());
        }
    }

    @Test
    void savesClassificationRulesThroughApiAndRetainsDisabledDrafts() throws Exception {
        try (var fixture = fixture()) {
            var payload = JsonParser.parseString(categoryZone("Rules")).getAsJsonObject();
            var options = JsonParser.parseString("""
                    {"scopeMode":"selection","ignoreMarkerPositions":true,
                    "ignoredMarkerPositions":[{"x":44,"y":64,"z":39}],
                    "ignoreRepeatedBlocks":true,"multiItemBindingsEnabled":true,
                    "multiItemBindings":[{"name":"Sculk","targetType":"marker-id",
                    "markerId":"minecraft:sculk","position":{"x":0,"y":64,"z":0},
                    "itemIds":"minecraft:sculk_sensor\\nminecraft:sculk_catalyst","expanded":true}]}
                    """).getAsJsonObject();
            payload.add("categoryOptions", options);
            var binding = payload.getAsJsonArray("bindings").get(0).getAsJsonObject();
            var draft = options.deepCopy();
            draft.addProperty("multiItemBindingsEnabled", false);
            draft.getAsJsonArray("multiItemBindings").get(0).getAsJsonObject()
                    .addProperty("itemIds", "unfinished draft");
            binding.addProperty("optionsEnabled", false);
            binding.add("categoryOptions", draft);
            var created = fixture.send("/v1/category-zones", "POST", payload.toString());
            assertEquals(201, created.statusCode());
            var response = object(created);
            var zone = response.getAsJsonArray("categoryZones").get(0).getAsJsonObject();
            for (String key : List.of("ignoreMarkerPositions", "ignoredMarkerPositions",
                    "ignoreRepeatedBlocks", "multiItemBindingsEnabled", "multiItemBindings")) {
                assertEquals(options.get(key), zone.getAsJsonObject("categoryOptions").get(key));
                assertEquals(draft.get(key), zone.getAsJsonArray("bindings").get(0).getAsJsonObject()
                        .getAsJsonObject("categoryOptions").get(key));
            }
            payload.add("revision", response.get("revision"));
            String path = "/v1/category-zones/" + zone.get("id").getAsString();
            for (String invalid : List.of("{\"ignoreRepeatedBlocks\":\"true\"}",
                    "{\"multiItemBindings\":[{\"unexpected\":1}]}",
                    "{\"ignoreMarkerPositions\":true,\"ignoredMarkerPositions\":[]}")) {
                payload.add("categoryOptions", JsonParser.parseString(invalid));
                assertEquals(400, fixture.send(path, "PUT", payload.toString()).statusCode());
            }
        }
    }

    @Test
    void savesMixedBulkStackLimitsAndRejectsInvalidAllocations() throws Exception {
        try (var fixture = fixture()) {
            var payload = JsonParser.parseString(categoryZone("Bulk")).getAsJsonObject();
            var options = JsonParser.parseString("""
                    {"scopeMode":"selection","storageMethod":"mixed","bulkStacks":27}
                    """).getAsJsonObject();
            payload.add("categoryOptions", options);
            var created = fixture.send("/v1/category-zones", "POST", payload.toString());
            assertEquals(201, created.statusCode());
            var response = object(created);
            var zone = response.getAsJsonArray("categoryZones").get(0).getAsJsonObject();
            String path = "/v1/category-zones/" + zone.get("id").getAsString();
            assertEquals(27, zone.getAsJsonArray("bindings").get(0).getAsJsonObject()
                    .getAsJsonObject("storagePolicy").get("looseSlots").getAsInt());
            for (int stacks : List.of(0, 54)) {
                options.addProperty("bulkStacks", stacks);
                payload.add("revision", response.get("revision"));
                var updated = fixture.send(path, "PUT", payload.toString());
                assertEquals(200, updated.statusCode());
                response = object(updated);
                zone = response.getAsJsonArray("categoryZones").get(0).getAsJsonObject();
                assertEquals(stacks, zone.getAsJsonObject("categoryOptions")
                        .get("bulkStacks").getAsInt());
                var policy = zone.getAsJsonArray("bindings").get(0).getAsJsonObject()
                        .getAsJsonObject("storagePolicy");
                assertEquals("MIXED", policy.get("mode").getAsString());
                assertEquals(stacks, policy.get("looseSlots").getAsInt());
                assertTrue(policy.get("allowPartialBoxes").getAsBoolean());
            }
            payload.add("revision", response.get("revision"));
            var binding = payload.getAsJsonArray("bindings").get(0).getAsJsonObject();
            var local = options.deepCopy();
            binding.addProperty("optionsEnabled", true);
            binding.add("categoryOptions", local);
            for (boolean independent : List.of(false, true)) {
                for (String invalid : List.of("-1", "55", "1.5", "\"12\"", "true")) {
                    options.addProperty("bulkStacks", 27);
                    local.addProperty("bulkStacks", 9);
                    (independent ? local : options)
                            .add("bulkStacks", JsonParser.parseString(invalid));
                    assertEquals(400, fixture.send(path, "PUT",
                            payload.toString()).statusCode());
                }
            }
        }
    }

    @Test
    void togglesIndependentBindingsWithoutDiscardingTheirStoredOptions() throws Exception {
        try (var fixture = fixture()) {
            var payload = JsonParser.parseString(categoryZone("Independent")).getAsJsonObject();
            var global = JsonParser.parseString("""
                    {"scopeMode":"selection","recognitionMode":"marker","storageMethod":"bulk",
                    "noCacheLocation":"inside-box","cacheDestination":"",
                    "ignoreSupportBlock":false,"supportBlock":""}
                    """).getAsJsonObject();
            var local = global.deepCopy();
            local.addProperty("recognitionMode", "container-item");
            local.addProperty("storageMethod", "box");
            global.addProperty("bulkStacks", 13);
            local.addProperty("bulkStacks", 9);
            global.addProperty("specifyStanding", true);
            global.add("standingPosition", JsonParser.parseString("{\"x\":1,\"y\":65,\"z\":-2}"));
            local.addProperty("specifyStanding", true);
            local.add("standingPosition", JsonParser.parseString("{\"x\":4,\"y\":66,\"z\":-5}"));
            payload.add("categoryOptions", global);
            var input = payload.getAsJsonArray("bindings").get(0).getAsJsonObject();
            input.addProperty("optionsEnabled", true);
            input.add("categoryOptions", local);
            var created = fixture.send("/v1/category-zones", "POST", payload.toString());
            assertEquals(201, created.statusCode());
            var response = object(created);
            var zone = response.getAsJsonArray("categoryZones").get(0).getAsJsonObject();
            var binding = zone.getAsJsonArray("bindings").get(0).getAsJsonObject();
            assertEquals("BOX_ONLY", binding.getAsJsonObject("storagePolicy")
                    .get("mode").getAsString());
            assertEquals("MARKER_CONTAINER_CONTENTS", binding.get("ruleId").getAsString());
            String path = "/v1/category-zones/" + zone.get("id").getAsString();
            for (boolean enabled : List.of(false, true)) {
                input.addProperty("optionsEnabled", enabled);
                payload.add("revision", response.get("revision"));
                var updated = fixture.send(path, "PUT", payload.toString());
                assertEquals(200, updated.statusCode());
                response = object(updated);
                zone = response.getAsJsonArray("categoryZones").get(0).getAsJsonObject();
                binding = zone.getAsJsonArray("bindings").get(0).getAsJsonObject();
                assertEquals(enabled, binding.get("optionsEnabled").getAsBoolean());
                assertEquals(enabled ? "BOX_ONLY" : "NORMAL",
                        binding.getAsJsonObject("storagePolicy").get("mode").getAsString());
                assertEquals("box", binding.getAsJsonObject("categoryOptions")
                        .get("storageMethod").getAsString());
                assertEquals("bulk", zone.getAsJsonObject("categoryOptions")
                        .get("storageMethod").getAsString());
                assertEquals(9, binding.getAsJsonObject("categoryOptions")
                        .get("bulkStacks").getAsInt());
                assertEquals(13, zone.getAsJsonObject("categoryOptions")
                        .get("bulkStacks").getAsInt());
                assertEquals(enabled ? 9 : 13, binding.getAsJsonObject("storagePolicy")
                        .get("looseSlots").getAsInt());
                var standing = binding.getAsJsonObject("standingArea");
                assertEquals(enabled ? 4 : 1, standing.get("firstX").getAsInt());
                assertEquals(standing.get("firstX"), standing.get("secondX"));
                assertEquals(enabled ? 67 : 66, standing.get("firstY").getAsInt());
                assertEquals(standing.get("firstY"), standing.get("secondY"));
                assertFalse(binding.getAsJsonObject("categoryOptions").has("standingPosition"));
                assertFalse(zone.getAsJsonObject("categoryOptions").has("specifyStanding"));
                assertEquals(enabled ? -5 : -2, standing.get("firstZ").getAsInt());
                assertEquals(enabled ? 4 : 1, binding.getAsJsonObject("standingPlan")
                        .getAsJsonArray("points").get(0).getAsJsonObject()
                        .getAsJsonObject("position").get("x").getAsInt());
            }
            local.addProperty("specifyStanding", false);
            payload.add("revision", response.get("revision"));
            var disabled = fixture.send(path, "PUT", payload.toString());
            assertEquals(200, disabled.statusCode());
            response = object(disabled);
            binding = response.getAsJsonArray("categoryZones").get(0).getAsJsonObject()
                    .getAsJsonArray("bindings").get(0).getAsJsonObject();
            assertTrue(!binding.has("standingArea") || binding.get("standingArea").isJsonNull());
            assertFalse(binding.getAsJsonObject("standingPlan").get("enabled").getAsBoolean());
            assertEquals(4, binding.getAsJsonObject("standingPlan").getAsJsonArray("points")
                    .get(0).getAsJsonObject().getAsJsonObject("position").get("x").getAsInt());
            payload.add("revision", response.get("revision"));
            local.addProperty("specifyStanding", true);
            for (String point : List.of("null", "{}", "{\"x\":0.5,\"y\":64,\"z\":0}",
                    "{\"x\":2147483648,\"y\":64,\"z\":0}",
                    "{\"x\":0,\"y\":2147483647,\"z\":0}")) {
                local.add("standingPosition", JsonParser.parseString(point));
                assertEquals(400, fixture.send(path, "PUT", payload.toString()).statusCode());
            }
        }
    }

    @Test
    void createsAndRenamesBindingsWithoutLosingNamesForOlderClients() throws Exception {
        try (var fixture = fixture()) {
            JsonObject payload = JsonParser.parseString(categoryZone("Named")).getAsJsonObject();
            var binding = payload.getAsJsonArray("bindings").get(0).getAsJsonObject();
            binding.addProperty("name", "石材");
            var created = fixture.send("/v1/category-zones", "POST", payload.toString());
            assertEquals(201, created.statusCode());
            var response = object(created);
            var zone = response.getAsJsonArray("categoryZones").get(0).getAsJsonObject();
            String path = "/v1/category-zones/" + zone.get("id").getAsString();
            assertEquals("石材", zone.getAsJsonArray("bindings").get(0).getAsJsonObject()
                    .get("name").getAsString());

            binding.addProperty("name", "A1");
            payload.add("revision", response.get("revision"));
            var updated = fixture.send(path, "PUT", payload.toString());
            assertEquals(200, updated.statusCode());
            response = object(updated);
            zone = response.getAsJsonArray("categoryZones").get(0).getAsJsonObject();
            assertEquals("A1", zone.getAsJsonArray("bindings").get(0).getAsJsonObject()
                    .get("name").getAsString());

            binding.remove("name");
            payload.add("revision", response.get("revision"));
            var legacy = fixture.send(path, "PUT", payload.toString());
            assertEquals(200, legacy.statusCode());
            zone = object(legacy).getAsJsonArray("categoryZones").get(0).getAsJsonObject();
            assertEquals("A1", zone.getAsJsonArray("bindings").get(0).getAsJsonObject()
                    .get("name").getAsString());
            var reloaded = fixture.send(path, "GET", null);
            assertEquals(200, reloaded.statusCode());
            assertEquals("A1", object(reloaded).getAsJsonArray("bindings").get(0).getAsJsonObject()
                    .get("name").getAsString());
        }
    }

    @Test
    void servesTheCoordinateTemplateAssetsAndItsCoordinateResources() throws Exception {
        try (var fixture = fixture()) {
            var page = fixture.send("/coordinates.html", "GET", null);
            assertEquals(200, page.statusCode());
            assertTrue(page.body().contains("class=\"coordinate-shell\""));
            assertTrue(page.body().contains("src=\"/coordinate-editor.js?v="));
            for (String path : List.of("/coordinate-editor.js", "/coordinate-editor-model.js")) {
                var asset = fixture.send(path, "GET", null);
                assertEquals(200, asset.statusCode());
                assertEquals("text/javascript; charset=utf-8",
                        asset.headers().firstValue("Content-Type").orElse(""));
            }
            var style = fixture.send("/coordinate-editor.css", "GET", null);
            assertEquals(200, style.statusCode());
            assertEquals("text/css; charset=utf-8",
                    style.headers().firstValue("Content-Type").orElse(""));
            assertEquals(200,
                    fixture.send("/v1/coordinate-resources", "GET", null).statusCode());
        }
    }

    @Test
    void readsTheCoordinateDirectoryAndRejectsStaleFolderWrites() throws Exception {
        try (var fixture = fixture()) {
            var region = fixture.send("/v1/regions", "POST", """
                    {"name":"Boxes","firstX":0,"firstY":64,"firstZ":0,
                    "secondX":2,"secondY":64,"secondZ":2,"storageMode":"BOX_PURE"}
                    """);
            assertEquals(201, region.statusCode());
            String path = "/v1/coordinate-resources";
            var directory = object(fixture.send(path, "GET", null));
            var regions = directory.getAsJsonArray("regions");
            assertEquals("BOX_PURE", regions.get(0).getAsJsonObject().get("storageMode").getAsString());
            for (String view : List.of("picker", "library")) {
                var result = object(fixture.send(path, "GET", null, "X-Stowling-View", view));
                assertEquals(regions, result.getAsJsonArray("regions"));
            }
            String revision = directory.get("revision").getAsString();
            String body = """
                    {"revision":"%s","name":"Collection"}
                    """.formatted(revision);
            String folders = "/v1/coordinate-folders";
            var created = fixture.send(folders, "POST", body);
            assertEquals(201, created.statusCode());
            assertEquals("Collection", object(created).getAsJsonObject("catalog")
                    .getAsJsonArray("folders").get(0).getAsJsonObject().get("name").getAsString());
            assertEquals(409, fixture.send(folders, "POST", body).statusCode());
        }
    }

    @Test
    void validatesSchematicUploads() throws Exception {
        var store = new ConfigStore(directory.resolve("material-collection.json"));
        store.loadOrReset();
        var service = new V2ControlServiceImpl(store, List::of);
        try (Fixture fixture = new Fixture(service)) {
            String path = "/v1/schematic-materials";
            assertEquals(405, fixture.send(path, "GET", null).statusCode());
            assertEquals(400, fixture.send(path, "POST", "invalid").statusCode());
        }
    }

    @Test
    void savesMaterialRequirementsWithoutStartingTheTask() throws Exception {
        var store = new ConfigStore(directory.resolve("saved-material-collection.json"));
        var region = new RegionDefinition(UUID.randomUUID(), "Delivery", 0, 64, 0, 2, 64, 2);
        store.save(store.loadOrReset().revision(), new AppConfig(
                AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(), List.of(region),
                List.of()));
        String target = "region:" + region.id();
        String requirements = new Gson().toJson(Map.of("minecraft:glass", 65));
        String body = new Gson().toJson(Map.of(
                "name", "Glass delivery",
                "steps", List.of(Map.of("moduleId", "COLLECT_SCHEMATIC_MATERIALS",
                        "parameters", Map.of("targetRef", target, "sourceZoneRef", target, "materials", requirements,
                                "boxedDelivery", "true", "singleMaterialBoxes", "true",
                                "iceInsteadOfWater", "true",
                                "skipWaterBuckets", "false", "skipLava", "false",
                                "collectShulkerBoxes", "false", "collectMinecarts", "true"))),
                "cleanupPolicy", Map.of("destinationRef", target, "resumeMode", "CONTINUE")));
        try (Fixture fixture = new Fixture(new V2ControlServiceImpl(store, List::of))) {
            var response = fixture.send("/v1/tasks", "POST", body);
            assertEquals(201, response.statusCode());
            var task = store.read().config().tasks().getFirst();
            assertEquals(target, task.steps().getFirst().parameters().get("sourceZoneRef"));
            assertEquals(requirements, task.steps().getFirst().parameters().get("materials"));
            assertEquals("true", task.steps().getFirst().parameters().get("boxedDelivery"));
            assertEquals("true", task.steps().getFirst().parameters().get("singleMaterialBoxes"));
            assertEquals("true", task.steps().getFirst().parameters().get("iceInsteadOfWater"));
            assertEquals("false", task.steps().getFirst().parameters().get("skipWaterBuckets"));
            assertEquals("false", task.steps().getFirst().parameters().get("skipLava"));
            assertEquals("false", task.steps().getFirst().parameters().get("collectShulkerBoxes"));
            assertEquals("true", task.steps().getFirst().parameters().get("collectMinecarts"));
            assertEquals(task.steps().getFirst().parameters(),
                    new ConfigStore(directory.resolve("saved-material-collection.json"))
                            .loadOrReset().config().tasks().getFirst().steps().getFirst()
                            .parameters());
            assertEquals(target, task.cleanupPolicy().destinationRef());
            assertEquals(400, fixture.send("/v1/tasks", "POST", body.replace(
                    "\"sourceZoneRef\":\"" + target + "\"",
                    "\"sourceZoneRef\":\"region:" + UUID.randomUUID() + "\"")).statusCode());
            assertEquals(400, fixture.send("/v1/tasks", "POST",
                    body.replace("Glass delivery", "Invalid delivery").replace(":65", ":-65")).statusCode());
            assertEquals(400, fixture.send("/v1/tasks", "POST", body
                    .replace("Glass delivery", "Conflicting water options")
                    .replace("\"skipWaterBuckets\":\"false\"", "\"skipWaterBuckets\":\"true\"")).statusCode());
            assertEquals(400, fixture.send("/v1/tasks", "POST", body
                    .replace("Glass delivery", "Invalid packing option")
                    .replace("\"singleMaterialBoxes\":\"true\"",
                            "\"singleMaterialBoxes\":\"invalid\"")).statusCode());
            for (String option : List.of("collectShulkerBoxes", "collectMinecarts")) {
                String value = task.steps().getFirst().parameters().get(option);
                assertEquals(400, fixture.send("/v1/tasks", "POST", body
                        .replace("Glass delivery", "Invalid material option")
                        .replace("\"" + option + "\":\"" + value + "\"",
                                "\"" + option + "\":\"invalid\"")).statusCode());
            }
            var status = object(fixture.send("/v1/status", "GET", null));
            assertEquals("IDLE", status.get("state").getAsString());
        }
    }

    @Test
    void servesTheNormalConsoleAndReportsInvalidConfigurationDetails()
            throws Exception {
        Path config = directory.resolve("stowling.json");
        Files.writeString(config, """
                {"schemaVersion":6,"pickupRegions":[]}
                """);
        var issues = StartupConfiguration.load(directory).issues();

        var server = V2ControlServer.recovery(issues, 0);
        try (Fixture fixture = new Fixture(server)) {
            assertTrue(Files.notExists(directory.resolve("stowling-api.token")));
            for (String path : List.of("/", "/index.html", "/tasks.html")) {
                var page = fixture.send(path, "GET", null);
                assertEquals(200, page.statusCode());
                assertTrue(page.body().contains("id=\"app-nav\""));
                assertTrue(!page.body().contains(config.toString()));
            }
            var response = fixture.send("/v1/status", "GET", null);
            assertEquals(200, response.statusCode());
            var status = object(response);
            assertEquals("CONFIG_INVALID", status.get("state").getAsString());
            var issue = status.getAsJsonArray("configurationIssues").get(0).getAsJsonObject();
            assertEquals(config.toString(), issue.get("file").getAsString());
            assertTrue(issue.get("detail").getAsString().contains("schemaVersion 6"));
            assertEquals(503, fixture.send("/v1/tasks", "POST", "{}").statusCode());
        }
    }

    @Test
    void opensTheNormalConsoleWithSavedUnstackableStorageRanges() throws Exception {
        Path path = directory.resolve("stowling.json");
        var first = new AreaBounds(1, 64, 0, 1, 64, 0);
        var second = new AreaBounds(2, 64, 0, 2, 64, 0);
        var bindings = List.of(
                new CategoryBindingDefinition(UUID.randomUUID(), first, first,
                        CategoryRuleRegistry.UNSTACKABLE),
                new CategoryBindingDefinition(UUID.randomUUID(), second, second,
                        CategoryRuleRegistry.UNSTACKABLE)
        );
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Tools", bindings);
        var saved = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(),
                List.of(), List.of(), List.of(zone));
        String original = new Gson().toJson(saved);
        Files.writeString(path, original);
        var configuration = StartupConfiguration.load(directory);

        assertTrue(configuration.issues().isEmpty());
        assertEquals(original, Files.readString(path));
        var service = new V2ControlServiceImpl(
                configuration.configs(), List::of);
        try (Fixture fixture = new Fixture(service)) {
            var status = object(fixture.send("/v1/status", "GET", null));
            assertEquals("IDLE", status.get("state").getAsString());
            assertTrue(status.get("configurationNotice").getAsString().contains("已载入"));
            var response = fixture.send("/v1/category-zones", "GET", null);
            assertEquals(200, response.statusCode());
            var zones = object(response).getAsJsonArray("categoryZones");
            assertEquals(2, zones.get(0).getAsJsonObject().getAsJsonArray("bindings").size());
        }
    }

    private AppConfig splitRemainderConfig(ConfigStore store) {
        var point = new CoordinatePoint(UUID.randomUUID(), "Point", 3, 64, 0);
        var extra = new CoordinatePoint(UUID.randomUUID(), "Unclassified", 4, 64, 0);
        var member = new CoordinatePoint(UUID.randomUUID(), "Member", 5, 64, 0);
        var source = new RegionDefinition(UUID.randomUUID(), "Cache", 0, 64, 0, 1, 64, 1);
        var region = new RegionDefinition(UUID.randomUUID(), "Robot", 10, 64, 0, 11, 64, 1);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Storage", List.of(
                new CategoryBindingDefinition(UUID.randomUUID(), new AreaBounds(8, 64, 0, 8, 64, 0),
                        new AreaBounds(8, 64, 1, 8, 64, 1), "DIRECT_BLOCK_ID")));
        var warehouse = new CoordinateCatalog.Warehouse(UUID.randomUUID(), "Warehouse",
                List.of("coordinate:" + member.id()));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(point, extra, member),
                List.of(), List.of(source, region), List.of(zone))
                .withCoordinateCatalog(new CoordinateCatalog(List.of(), List.of(warehouse), Map.of()));
        return store.save(store.loadOrReset().revision(), config).config();
    }

    private static JsonObject splitRemainderRequest(AppConfig config) {
        return JsonParser.parseString("""
                {"kind":"CLASSIFICATION","name":"Split","cacheLocationRef":"region:%s",
                 "classificationAreas":[{"categoryZoneRef":"category-zone:%s"}],
                 "remainderPolicy":{}}
                """.formatted(config.regions().getFirst().id(), config.categoryZones().getFirst().id()))
                .getAsJsonObject();
    }

    @Test
    void splitRemainderProtectsAllDestinationsAndReloadsIndependentSettings() throws Exception {
        var file = directory.resolve("split.json");
        var store = new ConfigStore(file);
        var config = splitRemainderConfig(store);
        var body = splitRemainderRequest(config);
        var point = config.coordinates().getFirst().id();
        var extra = config.coordinates().get(1).id();
        var region = config.regions().getLast().id();
        var warehouse = config.coordinateCatalog().warehouses().getFirst().id();
        var refs = List.of("coordinate:" + point, "region:" + region, "warehouse:" + warehouse);
        var policy = body.getAsJsonObject("remainderPolicy");
        var list = new Gson().toJsonTree(refs).getAsJsonArray();
        list.add(refs.getFirst());
        policy.add("overflowDestinationRefs", list);
        policy.addProperty("unclassifiableDestinationRef", "coordinate:" + extra);
        var cleanup = new JsonObject();
        cleanup.addProperty("packingPositionRef", "coordinate:" + UUID.randomUUID());
        cleanup.addProperty("yieldMode", "STAGE");
        body.add("cleanupPolicy", cleanup);
        var service = new V2ControlServiceImpl(store, List::of);
        try (var fixture = new Fixture(service)) {
            var created = fixture.send("/v1/auto-classify-tasks", "POST", body.toString());
            assertEquals(201, created.statusCode(), created.body());
            var item = object(created).getAsJsonObject("item");
            assertEquals(new Gson().toJsonTree(refs), item.getAsJsonObject("remainderPolicy")
                    .get("overflowDestinationRefs"));
            var saved = new ConfigStore(file).loadOrReset().config().autoClassifyTasks().getFirst();
            assertEquals(refs, saved.remainderPolicy().overflowDestinationRefs());
            assertEquals("coordinate:" + extra, saved.remainderPolicy().unclassifiableDestinationRef());
            assertNull(saved.cleanupPolicy().packingPositionRef());
            assertEquals("STAGE", saved.cleanupPolicy().yieldMode().name());
            assertNull(saved.legacyOverflowMode(refs.get(1)));
            assertNull(saved.legacyUnclassifiableMode());
            var revision = new JsonObject();
            revision.add("revision", object(created).get("revision"));
            for (String path : List.of("/v1/coordinates/" + point, "/v1/coordinates/" + extra)) {
                var blocked = fixture.send(path, "DELETE", revision.toString());
                assertEquals(409, blocked.statusCode(), blocked.body());
                assertEquals("Split", object(blocked).getAsJsonObject("error")
                        .getAsJsonArray("taskNames").get(0).getAsString());
            }
            for (String path : List.of("/v1/regions/" + region, "/v1/warehouses/" + warehouse)) {
                var blocked = fixture.send(path, "DELETE", revision.toString());
                assertEquals(400, blocked.statusCode(), blocked.body());
                assertTrue(object(blocked).getAsJsonObject("error").get("message").getAsString()
                        .contains("Split"), blocked.body());
            }
            body.add("revision", revision.get("revision"));
            policy.add("overflowDestinationRefs", new JsonArray());
            policy.addProperty("unclassifiableDestinationRef", "region:" + region);
            var updated = fixture.send("/v1/auto-classify-tasks/" + item.get("id").getAsString(),
                    "PUT", body.toString());
            assertEquals(200, updated.statusCode(), updated.body());
            var onlyUnclassified = new ConfigStore(file).read().config().autoClassifyTasks().getFirst();
            assertEquals(List.of(), onlyUnclassified.remainderPolicy().overflowDestinationRefs());
            assertEquals("region:" + region, onlyUnclassified.remainderPolicy().unclassifiableDestinationRef());
            revision.add("revision", object(updated).get("revision"));
            var blocked = fixture.send("/v1/regions/" + region, "DELETE", revision.toString());
            assertEquals(400, blocked.statusCode(), blocked.body());
            assertTrue(blocked.body().contains("Split"));
            assertEquals(200, fixture.send("/v1/coordinates/" + point, "DELETE", revision.toString())
                    .statusCode());
        }
    }

    @Test
    void splitRemainderRejectsMissingInvalidAndSourceReferences() throws Exception {
        var store = new ConfigStore(directory.resolve("invalid-split.json"));
        var config = splitRemainderConfig(store);
        var body = splitRemainderRequest(config);
        var policy = body.getAsJsonObject("remainderPolicy");
        var service = new V2ControlServiceImpl(store, List::of);
        try (var fixture = new Fixture(service)) {
            String endpoint = "/v1/auto-classify-tasks";
            String valid = "coordinate:" + config.coordinates().getFirst().id();
            for (String bad : List.of("region:" + UUID.randomUUID(), "coordinate:" + UUID.randomUUID(),
                    "warehouse:" + UUID.randomUUID(), "task:" + UUID.randomUUID(), "invalid",
                    body.get("cacheLocationRef").getAsString())) {
                policy.add("overflowDestinationRefs", new Gson().toJsonTree(List.of(valid, bad)));
                assertEquals(400, fixture.send(endpoint, "POST", body.toString()).statusCode(), bad);
                policy.add("overflowDestinationRefs", new JsonArray());
                policy.addProperty("unclassifiableDestinationRef", bad);
                assertEquals(400, fixture.send(endpoint, "POST", body.toString()).statusCode(), bad);
                policy.remove("unclassifiableDestinationRef");
            }
            for (String bad : List.of("null", "true", "[null]", "[17]", "[\"\"]")) {
                policy.add("overflowDestinationRefs", JsonParser.parseString(bad));
                assertEquals(400, fixture.send(endpoint, "POST", body.toString()).statusCode(), bad);
            }
            assertTrue(store.read().config().autoClassifyTasks().isEmpty());
        }
    }

    @Test
    void splitRemainderProjectsLegacyUntilExplicitClearAndIgnoresStaleSwitches() throws Exception {
        var file = directory.resolve("legacy-split.json");
        var store = new ConfigStore(file);
        var config = splitRemainderConfig(store);
        var body = splitRemainderRequest(config);
        String a = "region:" + config.regions().getLast().id();
        String b = "coordinate:" + config.coordinates().getFirst().id();
        body.addProperty("overflowEnabled", true);
        body.addProperty("overflowDestinationRef", a);
        body.addProperty("robotWarehouseMixedBoxes", false);
        var policy = body.getAsJsonObject("remainderPolicy");
        policy.addProperty("overflowEnabled", true);
        policy.addProperty("overflowDestinationRef", b);
        policy.addProperty("overflowPackingEnabled", true);
        var service = new V2ControlServiceImpl(store, List::of);
        try (var fixture = new Fixture(service)) {
            String endpoint = "/v1/auto-classify-tasks";
            var created = fixture.send(endpoint, "POST", body.toString());
            assertEquals(201, created.statusCode(), created.body());
            var item = object(created).getAsJsonObject("item");
            var displayed = item.getAsJsonObject("remainderPolicy");
            assertEquals(new Gson().toJsonTree(List.of(a, b)), displayed.get("overflowDestinationRefs"));
            assertEquals(b, displayed.get("unclassifiableDestinationRef").getAsString());
            String path = endpoint + "/" + item.get("id").getAsString();
            body.add("revision", object(created).get("revision"));
            body.remove("remainderPolicy");
            body.remove("overflowEnabled");
            body.remove("overflowDestinationRef");
            var retained = fixture.send(path, "PUT", body.toString());
            assertEquals(200, retained.statusCode(), retained.body());
            var legacy = new ConfigStore(file).read().config().autoClassifyTasks().getFirst();
            assertNull(legacy.remainderPolicy().overflowDestinationRefs());
            assertTrue(legacy.overflowEnabled());
            assertTrue(legacy.remainderPolicy().overflowPackingEnabled());
            assertFalse(legacy.robotWarehouseMixedBoxes());
            body.add("revision", object(retained).get("revision"));
            body.add("remainderPolicy", policy);
            policy.add("overflowDestinationRefs", new JsonArray());
            policy.addProperty("unclassifiableDestinationRef", "");
            var cleared = fixture.send(path, "PUT", body.toString());
            assertEquals(200, cleared.statusCode(), cleared.body());
            body.add("revision", object(cleared).get("revision"));
            body.addProperty("overflowEnabled", true);
            body.addProperty("overflowDestinationRef", a);
            policy.remove("overflowDestinationRefs");
            var stale = fixture.send(path, "PUT", body.toString());
            assertEquals(200, stale.statusCode(), stale.body());
            var saved = new ConfigStore(file).loadOrReset().config().autoClassifyTasks().getFirst();
            assertFalse(saved.overflowEnabled());
            assertEquals("", saved.overflowDestinationRef());
            assertFalse(saved.remainderPolicy().overflowPackingEnabled());
            assertFalse(saved.remainderPolicy().overflowEnabled());
            assertNull(saved.remainderPolicy().overflowDestinationRef());
            assertEquals(List.of(), saved.remainderPolicy().overflowDestinationRefs());
            var listed = object(fixture.send(endpoint, "GET", null)).getAsJsonArray("items")
                    .get(0).getAsJsonObject().getAsJsonObject("remainderPolicy");
            assertEquals(new JsonArray(), listed.get("overflowDestinationRefs"));
            assertTrue(listed.get("unclassifiableDestinationRef").isJsonNull());
        }
    }

    @Test
    void automaticTaskAreaUsesCoordinateSettingsWithoutTaskLevelFields() throws Exception {
        var store = new ConfigStore(directory.resolve("layout-recognition.json"));
        var point = new dev.stowling.v2.model.CoordinatePoint(UUID.randomUUID(), "Drops", 0, 64, 0);
        var region = new RegionDefinition(UUID.randomUUID(), "Cache", 0, 64, 0, 1, 64, 1);
        var robotRegion = new RegionDefinition(UUID.randomUUID(), "Robot", 10, 64, 0, 11, 64, 1);
        var binding = new dev.stowling.v2.model.CategoryBindingDefinition(UUID.randomUUID(),
                new dev.stowling.v2.model.AreaBounds(5, 64, 0, 5, 64, 0),
                new dev.stowling.v2.model.AreaBounds(5, 64, 1, 5, 64, 1), "DIRECT_BLOCK_ID");
        var zone = new dev.stowling.v2.model.CategoryZoneDefinition(UUID.randomUUID(), "Storage",
                List.of(binding));
        store.save(store.loadOrReset().revision(), new dev.stowling.v2.model.AppConfig(
                dev.stowling.v2.model.AppConfig.CURRENT_SCHEMA_VERSION, List.of(point),
                List.of(), List.of(region, robotRegion), List.of(zone)));
        var service = new V2ControlServiceImpl(store, List::of);
        String body = """
                {"name":"Automatic","collectionEnabled":true,
                "classificationEnabled":true,"detection":{"coordinateRef":"coordinate:%s",
                "pickupRadius":8,"intervalSeconds":6},"cacheLocationRef":"region:%s",
                "classificationAreas":[{"categoryZoneRef":"category-zone:%s",
                "storagePolicy":{"mode":"BOX_ONLY","loosePercent":25}}],
                "collectionPriority":"NORMAL",
                "cachePolicy":{"enabled":true,"mode":"CLASSIFY_FIRST","thresholdPercent":65},
                "cleanupPolicy":{"emptyBoxWarehouse":{"enabled":true,"warehouseRef":
                "coordinate:%s","retainInCache":true,"cacheLimit":9}},
                "remainderPolicy":{"unclassifiableEnabled":true,
                "unclassifiableDestinationRef":"coordinate:%s","overflowEnabled":true,
                "overflowDestinationRef":"coordinate:%s","robotWarehouseFirstEnabled":true,
                "overflowPackingEnabled":true},
                "overflowEnabled":true,"overflowDestinationRef":"region:%s",
                "robotWarehouseMixedBoxes":false}
                """.formatted(point.id(), region.id(), zone.id(), point.id(), point.id(), point.id(),
                        robotRegion.id());
        try (Fixture fixture = new Fixture(service)) {
            var response = fixture.send("/v1/auto-classify-tasks", "POST", body);
            assertEquals(201, response.statusCode());
            var item = object(response).getAsJsonObject("item");
            assertFalse(item.get("enabled").getAsBoolean());
            assertEquals(6, item.getAsJsonObject("detection").get("intervalSeconds").getAsInt());
            assertTrue(item.getAsJsonObject("cachePolicy").get("enabled").getAsBoolean());
            assertEquals("CLASSIFY_FIRST",
                    item.getAsJsonObject("cachePolicy").get("mode").getAsString());
            assertEquals(65,
                    item.getAsJsonObject("cachePolicy").get("thresholdPercent").getAsInt());
            var boxes = item.getAsJsonObject("cleanupPolicy").getAsJsonObject("emptyBoxWarehouse");
            assertEquals("coordinate:" + point.id(), boxes.get("warehouseRef").getAsString());
            assertEquals(9, boxes.get("cacheLimit").getAsInt());
            assertEquals("region:" + robotRegion.id(),
                    item.get("overflowDestinationRef").getAsString());
            assertFalse(item.get("robotWarehouseMixedBoxes").getAsBoolean());
            assertEquals(400, fixture.send("/v1/auto-classify-tasks", "POST",
                    body.replace("\"robotWarehouseMixedBoxes\":false",
                            "\"robotWarehouseMixedBoxes\":\"false\"")).statusCode());
            var remainders = item.getAsJsonObject("remainderPolicy");
            assertFalse(remainders.has("robotWarehouseFirstEnabled"));
            assertTrue(remainders.get("overflowPackingEnabled").getAsBoolean());
            assertEquals(400, fixture.send("/v1/auto-classify-tasks", "POST",
                    body.replace("\"overflowPackingEnabled\":true",
                            "\"overflowPackingEnabled\":\"true\"")).statusCode());
            assertTrue(remainders.get("unclassifiableEnabled").getAsBoolean());
            assertEquals("coordinate:" + point.id(),
                    remainders.get("overflowDestinationRef").getAsString());
            assertEquals(remainders, new Gson().toJsonTree(
                    new ConfigStore(directory.resolve("layout-recognition.json"))
                            .loadOrReset().config().autoClassifyTasks().getFirst().remainderPolicy()));
            assertEquals(400, fixture.send("/v1/auto-classify-tasks", "POST",
                    body.replace("\"unclassifiableEnabled\":true",
                            "\"unclassifiableEnabled\":\"true\"")).statusCode());
            assertEquals(400, fixture.send("/v1/auto-classify-tasks", "POST",
                    body.replace("\"unclassifiableDestinationRef\":\"coordinate:" + point.id(),
                            "\"unclassifiableDestinationRef\":\"region:" + region.id()))
                    .statusCode());
            assertEquals(400, fixture.send("/v1/auto-classify-tasks", "POST",
                    body.replace("\"cacheLimit\":9", "\"cacheLimit\":1.5")).statusCode());
            assertEquals(400, fixture.send("/v1/auto-classify-tasks", "POST",
                    body.replace("\"retainInCache\":true", "\"retainInCache\":\"true\""))
                    .statusCode());
            assertEquals(65, new ConfigStore(directory.resolve("layout-recognition.json"))
                    .loadOrReset().config().autoClassifyTasks().getFirst()
                    .cachePolicy().thresholdPercent());
            assertEquals(400, fixture.send("/v1/auto-classify-tasks", "POST",
                    body.replace("\"thresholdPercent\":65", "\"thresholdPercent\":101"))
                    .statusCode());
            assertEquals(400, fixture.send("/v1/auto-classify-tasks", "POST",
                    body.replace("\"enabled\":true", "\"enabled\":\"true\"")).statusCode());
            var area = item.getAsJsonArray("classificationAreas").get(0).getAsJsonObject();
            assertEquals("category-zone:" + zone.id(), area.get("categoryZoneRef").getAsString());
            assertFalse(area.has("storagePolicy"));
            assertEquals(binding.storagePolicy(), store.read().config().categoryZones()
                    .getFirst().bindings().getFirst().storagePolicy());
            assertTrue(!area.has("ruleId"));
            assertTrue(!area.has("markerSources"));
            var update = JsonParser.parseString(body).getAsJsonObject();
            update.add("revision", object(response).get("revision"));
            update.getAsJsonObject("remainderPolicy").remove("robotWarehouseFirstEnabled");
            update.getAsJsonObject("remainderPolicy").addProperty("unclassifiableEnabled", false);
            update.getAsJsonObject("remainderPolicy").addProperty("overflowEnabled", false);
            String path = "/v1/auto-classify-tasks/" + item.get("id").getAsString();
            var updated = fixture.send(path, "PUT", update.toString());
            assertEquals(200, updated.statusCode());
            assertEquals(update.getAsJsonObject("remainderPolicy"),
                    object(updated).getAsJsonObject("item").getAsJsonObject("remainderPolicy"));
            var reopened = new ConfigStore(directory.resolve("layout-recognition.json"))
                    .read().config().autoClassifyTasks().getFirst().remainderPolicy();
            assertFalse(reopened.overflowEnabled());
            assertTrue(reopened.overflowPackingEnabled());

            update.add("revision", object(updated).get("revision"));
            update.getAsJsonObject("remainderPolicy").addProperty("overflowEnabled", true);
            update.getAsJsonObject("remainderPolicy").addProperty("overflowPackingEnabled", false);
            assertEquals(200, fixture.send(path, "PUT", update.toString()).statusCode());
            var packingOff = new ConfigStore(directory.resolve("layout-recognition.json"))
                    .read().config().autoClassifyTasks().getFirst().remainderPolicy();
            assertTrue(packingOff.overflowEnabled());
            assertFalse(packingOff.overflowPackingEnabled());

            String pickupBody = """
                    {"name":"PickupPack","kind":"PICKUP","enabled":false,
                    "collectionEnabled":true,"classificationEnabled":false,
                    "detection":{"coordinateRef":"region:%s","pickupRadius":null,"intervalSeconds":5},
                    "cacheLocationRef":"region:%s","classificationAreas":[],
                    "collectionPriority":"NORMAL",
                    "cachePolicy":{"enabled":true,"mode":"PACK_FIRST","thresholdPercent":75,
                    "emptyBoxSourceRef":"coordinate:%s","packingMode":"MIXED_ITEM"}}
                    """.formatted(robotRegion.id(), region.id(), point.id());
            var pickupRes = fixture.send("/v1/auto-classify-tasks", "POST", pickupBody);
            assertEquals(201, pickupRes.statusCode());
            var pickupPolicy = object(pickupRes).getAsJsonObject("item").getAsJsonObject("cachePolicy");
            assertTrue(pickupPolicy.get("enabled").getAsBoolean());
            assertEquals("coordinate:" + point.id(), pickupPolicy.get("emptyBoxSourceRef").getAsString());
            assertEquals("MIXED_ITEM", pickupPolicy.get("packingMode").getAsString());
        }
    }

    @Test
    void autoEatSavingAndListeningUseSeparateRoutes() throws Exception {
        var store = new ConfigStore(directory.resolve("auto-eat-listening.json"));
        var revision = store.loadOrReset().revision();
        var service = new V2ControlServiceImpl(store, List::of);
        String body = """
                {"revision":"%s","name":"Meal","foodItemId":"minecraft:bread",
                "foodLevelThreshold":18,"intervalSeconds":2}
                """.formatted(revision);
        try (Fixture fixture = new Fixture(service)) {
            var created = fixture.send("/v1/auto-eat-tasks", "POST", body);
            assertEquals(201, created.statusCode());
            var saved = object(created);
            String path = "/v1/auto-eat-tasks/" + saved.get("taskId").getAsString();
            String savedRevision = saved.get("revision").getAsString();
            String start = new Gson().toJson(Map.of("revision", savedRevision));
            assertEquals(405, fixture.send(path + "/start", "GET", null).statusCode());
            assertTrue(service.taskRuns().triggers().isEmpty());

            var started = fixture.send(path + "/start", "POST", start);
            assertEquals(409, started.statusCode());
            assertEquals(savedRevision, service.autoEatTasks().revision());
            assertTrue(service.taskRuns().triggers().isEmpty());
        }
    }

    @Test
    void acceptsWholeStorageForRotatedSlicesAndKeepsItOnEveryCopy() throws Exception {
        try (Fixture fixture = fixture()) {
            JsonObject payload = JsonParser.parseString("""
                    {"name":"Rotated","bindings":[{
                    "markerFirstX":11,"markerFirstY":-40,"markerFirstZ":46,
                    "markerSecondX":10,"markerSecondY":-40,"markerSecondZ":46,
                    "storageFirstX":10,"storageFirstY":-38,"storageFirstZ":46,
                    "storageSecondX":10,"storageSecondY":-36,"storageSecondZ":47,
                    "ruleId":"MARKER_CONTAINER_CONTENTS","wholeStorage":true}],
                    "expansion":{"firstX":10,"firstY":-40,"firstZ":46,
                    "secondX":11,"secondY":-36,"secondZ":51,
                    "direction":"Z_POSITIVE","step":2}}
                    """).getAsJsonObject();
            HttpResponse<String> created = fixture.send("/v1/category-zones", "POST",
                    payload.toString());
            assertEquals(201, created.statusCode());
            JsonArray bindings = object(created).getAsJsonArray("categoryZones")
                    .get(0).getAsJsonObject().getAsJsonArray("bindings");
            assertEquals(3, bindings.size());
            for (JsonElement binding : bindings) {
                assertTrue(binding.getAsJsonObject().get("wholeStorage").getAsBoolean());
            }
            JsonObject third = bindings.get(2).getAsJsonObject().getAsJsonObject("storageArea");
            assertEquals(50, third.get("firstZ").getAsInt());
            assertEquals(51, third.get("secondZ").getAsInt());
            payload.getAsJsonArray("bindings").get(0).getAsJsonObject()
                    .addProperty("wholeStorage", "true");
            assertEquals(400, fixture.send("/v1/category-zones", "POST",
                    payload.toString()).statusCode());
        }
    }

    @Test
    void acceptsAndPersistsTheOptionalLooseRefillSwitch() throws Exception {
        try (Fixture fixture = fixture()) {
            JsonObject payload = JsonParser.parseString(categoryZone("Refill")).getAsJsonObject();
            JsonObject policy = JsonParser.parseString("""
                    {"mode":"MIXED","loosePercent":50,"allowPartialBoxes":false,
                    "refillLoose":true}
                    """).getAsJsonObject();
            payload.getAsJsonArray("bindings").get(0).getAsJsonObject()
                    .add("storagePolicy", policy);
            assertEquals(201, fixture.send("/v1/category-zones", "POST",
                    payload.toString()).statusCode());
            JsonObject saved = object(fixture.send("/v1/category-zones", "GET", null))
                    .getAsJsonArray("categoryZones").get(0).getAsJsonObject()
                    .getAsJsonArray("bindings").get(0).getAsJsonObject()
                    .getAsJsonObject("storagePolicy");
            assertTrue(saved.get("refillLoose").getAsBoolean());
        }
    }

    @Test
    void persistsMixedRefillSubSwitchRejectsRetiredSwitchAndServesAnomalyEndpoints()
            throws Exception {
        var store = new ConfigStore(directory.resolve("mixed-refill-api.json"));
        store.loadOrReset();
        var service = new V2ControlServiceImpl(store, List::of);
        try (var fixture = new Fixture(service)) {
            JsonObject zonePayload = JsonParser.parseString(categoryZone("MixedZone"))
                    .getAsJsonObject();
            JsonObject options = JsonParser.parseString("""
                    {"scopeMode":"selection","recognitionMode":"marker","storageMethod":"mixed",
                    "noCacheLocation":"inside-box","cacheDestination":"","ignoreSupportBlock":false,
                    "supportBlock":"","bulkStacks":27,"refillLoose":true,
                    "refillLooseFullBoxes":true}
                    """).getAsJsonObject();
            zonePayload.add("categoryOptions", options);
            zonePayload.getAsJsonArray("bindings").get(0).getAsJsonObject().add("storagePolicy",
                    JsonParser.parseString("""
                            {"mode":"MIXED","loosePercent":50,"allowPartialBoxes":true,
                            "refillLoose":true,"refillLooseFullBoxes":true,"looseSlots":27}
                            """));
            var zoneResp = fixture.send("/v1/category-zones", "POST", zonePayload.toString());
            assertEquals(201, zoneResp.statusCode());
            JsonObject savedZone = object(zoneResp).getAsJsonArray("categoryZones")
                    .get(0).getAsJsonObject();
            String zoneId = savedZone.get("id").getAsString();
            JsonObject savedPolicy = savedZone.getAsJsonArray("bindings").get(0).getAsJsonObject()
                    .getAsJsonObject("storagePolicy");
            assertTrue(savedPolicy.get("refillLoose").getAsBoolean());
            assertTrue(savedPolicy.get("refillLooseFullBoxes").getAsBoolean());

            var regionResp = fixture.send("/v1/regions", "POST", """
                    {"name":"Cache","firstX":0,"firstY":64,"firstZ":0,
                    "secondX":1,"secondY":64,"secondZ":1}
                    """);
            assertEquals(201, regionResp.statusCode());
            String regionId = object(regionResp).getAsJsonArray("regions").get(0)
                    .getAsJsonObject().get("id").getAsString();

            String classifyBody = """
                    {"name":"分类主线","kind":"CLASSIFICATION",
                    "cacheLocationRef":"region:%s",
                    "classificationAreas":[{"categoryZoneRef":"category-zone:%s"}],
                    "collectionPriority":"NORMAL"}
                    """.formatted(regionId, zoneId);
            var taskResp = fixture.send("/v1/auto-classify-tasks", "POST", classifyBody);
            assertEquals(201, taskResp.statusCode());
            assertFalse(object(taskResp).getAsJsonObject("item")
                    .has("mixedLooseRefillEnabled"));
            String retiredBody = """
                    {"name":"分类旧开关","kind":"CLASSIFICATION",
                    "cacheLocationRef":"region:%s",
                    "classificationAreas":[{"categoryZoneRef":"category-zone:%s"}],
                    "collectionPriority":"NORMAL",
                    "mixedLooseRefillEnabled":true}
                    """.formatted(regionId, zoneId);
            assertEquals(400, fixture.send("/v1/auto-classify-tasks", "POST", retiredBody)
                    .statusCode());

            assertFalse(object(taskResp).getAsJsonObject("item").has("unifiedOverflowRoutingEnabled"));
            assertEquals(400, fixture.send("/v1/auto-classify-tasks", "POST",
                    retiredBody.replace("mixedLooseRefillEnabled", "unifiedOverflowRoutingEnabled")).statusCode());

            assertEquals(405, fixture.send("/v1/task-anomalies", "POST", "{}").statusCode());
            var emptyList = fixture.send("/v1/task-anomalies", "GET", null);
            assertEquals(200, emptyList.statusCode());
            assertEquals(0, object(emptyList).getAsJsonArray("items").size());
            assertEquals(200, fixture.send("/v1/task-anomalies", "DELETE", null).statusCode());
            assertEquals(200, fixture.send("/v1/task-anomalies/" + UUID.randomUUID(),
                    "DELETE", null).statusCode());
        }
    }

    @Test
    void servesWarehouseInventoryAndItsBrowserAssets() throws Exception {
        try (Fixture fixture = fixture()) {
            assertEquals(200, fixture.send(
                    "/v1/warehouse-inventory", "GET", null).statusCode());
            assertEquals(405, fixture.send(
                    "/v1/warehouse-inventory", "POST", "{}").statusCode());
            for (String asset : List.of("/storage.html", "/storage.js", "/warehouse-model.js")) {
                assertEquals(200, fixture.send(asset, "GET", null).statusCode());
            }
        }
    }

    @TempDir
    Path directory;

    @Test
    void revalidatesStaticResourcesWithIfNoneMatch() throws Exception {
        String path = "/styles.css";
        try (Fixture fixture = fixture()) {
            var first = fixture.send(path, "GET", null);
            assertEquals(200, first.statusCode());
            assertFalse(first.body().isEmpty());
            assertEquals("no-cache", first.headers().firstValue("Cache-Control").orElseThrow());
            String etag = first.headers().firstValue("ETag").orElseThrow();
            assertFalse(etag.isBlank());

            for (String condition : List.of(etag, "W/" + etag, "\"other\", W/" + etag, "*")) {
                var hit = fixture.send(path, "GET", null, "If-None-Match", condition);
                assertEquals(304, hit.statusCode(), condition);
                assertEquals("", hit.body());
                assertEquals(etag, hit.headers().firstValue("ETag").orElseThrow());
                assertEquals("no-cache", hit.headers().firstValue("Cache-Control").orElseThrow());
            }

            var miss = fixture.send(path, "GET", null, "If-None-Match", "\"other\"");
            assertEquals(200, miss.statusCode());
            assertEquals(first.body(), miss.body());
            assertEquals(etag, miss.headers().firstValue("ETag").orElseThrow());
        }
    }

    @Test
    void dynamicAndErrorResponsesKeepNoStore() throws Exception {
        try (Fixture fixture = fixture()) {
            var status = fixture.send("/v1/status", "GET", null, "If-None-Match", "*");
            assertEquals(200, status.statusCode());
            assertEquals("no-store", status.headers().firstValue("Cache-Control").orElseThrow());
            var error = fixture.send("/styles.css", "POST", null, "If-None-Match", "*");
            assertEquals(405, error.statusCode());
            assertEquals("no-store", error.headers().firstValue("Cache-Control").orElseThrow());
        }
    }

    @Test
    void appliesSecurityHeadersAndEnforcesAllowedMethods() throws Exception {
        try (Fixture fixture = fixture()) {
            assertTrue(Files.notExists(directory.resolve("stowling-api.token")));
            HttpResponse<String> page = fixture.send("/", "GET", null);
            assertEquals(200, page.statusCode());
            assertTrue(page.headers()
                    .firstValue("Content-Security-Policy")
                    .orElse("")
                    .contains("default-src 'self'"));
            assertEquals(
                    "nosniff",
                    page.headers()
                            .firstValue("X-Content-Type-Options")
                            .orElse("")
            );
            HttpResponse<String> triggerModel = fixture.send(
                    "/v2-trigger-model.js",
                    "GET",
                    null
            );
            assertEquals(200, triggerModel.statusCode());
            assertTrue(triggerModel.body().contains(
                    "window.StowlingTriggerModel"
            ));

            for (String path : List.of(
                    "/auto-classify-task-model.js",
                    "/auto-classify-ui.js"
            )) {
                HttpResponse<String> asset = fixture.send(
                        path,
                        "GET",
                        null
                );
                assertEquals(200, asset.statusCode(), path);
            }
            HttpResponse<String> autoClassify = fixture.send(
                    "/v1/auto-classify-tasks",
                    "GET",
                    null
            );
            assertEquals(200, autoClassify.statusCode());
            assertTrue(autoClassify.body().contains("\"items\""));

            assertEquals(200, fixture.send("/v1/status", "GET", null).statusCode());
            assertEquals(200, fixture.send("/v1/task-folders", "GET", null).statusCode());
            assertEquals(200, fixture.send("/v1/auto-eat-tasks", "GET", null).statusCode());

            HttpResponse<String> wrongMethod = fixture.send(
                    "/v1/coordinates",
                    "PATCH",
                    ""
            );
            assertEquals(405, wrongMethod.statusCode());
            assertEquals(
                    "GET, POST",
                    wrongMethod.headers().firstValue("Allow").orElse("")
            );
        }
    }

    @Test
    void servesInventoryWebRoutesAndTaskAssets() throws Exception {
        try (Fixture fixture = fixture()) {
            for (String path : List.of(
                    "/storage.html",
                    "/storage.js",
                    "/task-select-ui.js",
                    "/pickup-task-settings.css"
            )) {
                HttpResponse<String> response = fixture.send(
                        path,
                        "GET",
                        null
                );
                assertEquals(200, response.statusCode(), path);
            }

            HttpResponse<String> tasksPage = fixture.send(
                    "/tasks.html",
                    "GET",
                    null
            );
            assertEquals(200, tasksPage.statusCode());
            assertTrue(tasksPage.body().contains("aria-controls=\"auto-eat-draft-body\""));
            assertTrue(tasksPage.body().contains(
                    "<div id=\"auto-eat-draft-body\" class=\"pickup-task-body\" hidden>"
            ));
            assertFalse(tasksPage.body().contains("id=\"auto-eat-dialog\""));
            assertEquals(200, fixture.send("/auto-eat-ui.js", "GET", null).statusCode());

            HttpResponse<String> taskMonitorModel = fixture.send(
                    "/task-monitor-model.js",
                    "GET",
                    null
            );
            assertEquals(200, taskMonitorModel.statusCode());
            assertEquals(
                    "text/javascript; charset=utf-8",
                    taskMonitorModel.headers()
                            .firstValue("Content-Type")
                            .orElse("")
            );

            HttpResponse<String> moveTaskModel = fixture.send(
                    "/move-task-model.js",
                    "GET",
                    null
            );
            assertEquals(200, moveTaskModel.statusCode());
            assertEquals(
                    "text/javascript; charset=utf-8",
                    moveTaskModel.headers()
                            .firstValue("Content-Type")
                            .orElse("")
            );
            assertTrue(moveTaskModel.body().contains(
                    "window.StowlingMoveTaskModel"
            ));
        }
    }

    @Test
    void removesEveryLegacyRoute() throws Exception {
        try (Fixture fixture = fixture()) {
            for (String path : List.of(
                    "/v1/config/coordinates",
                    "/v1/task-definitions",
                    "/v1/task-definitions/example",
                    "/v1/containers",
                    "/v1/pickup"
            )) {
                HttpResponse<String> response = fixture.send(
                        path,
                        "GET",
                        null
                );
                assertEquals(404, response.statusCode(), path);
            }
        }
    }

    @Test
    void managesTaskFoldersAndClearsTaskAssignmentsOnDelete() throws Exception {
        try (Fixture fixture = fixture()) {
            HttpResponse<String> createdFolder = fixture.send(
                    "/v1/task-folders",
                    "POST",
                    "{\"name\":\"Farm\"}"
            );
            assertEquals(201, createdFolder.statusCode());
            JsonObject folder = object(createdFolder)
                    .getAsJsonArray("folders")
                    .get(0)
                    .getAsJsonObject();
            String folderId = folder.get("id").getAsString();
            assertEquals(
                    "Farm",
                    folder.get("name").getAsString()
            );

            HttpResponse<String> createdTask = fixture.send(
                    "/v1/tasks",
                    "POST",
                    """
                            {"name":"Harvest","folderId":"%s","steps":[{
                            "moduleId":"MOVE_TO_COORDINATE",
                            "parameters":{"targetRef":"output:container"}}]}
                            """.formatted(folderId)
            );
            assertEquals(201, createdTask.statusCode());
            String createdTaskId = object(createdTask)
                    .get("taskId")
                    .getAsString();
            HttpResponse<String> listedTasks = fixture.send(
                    "/v1/tasks",
                    "GET",
                    null
            );
            JsonObject task = object(listedTasks).getAsJsonArray("tasks")
                    .get(0)
                    .getAsJsonObject();
            assertEquals(folderId, task.get("folderId").getAsString());
            assertEquals(createdTaskId, task.get("id").getAsString());
            String revision = object(listedTasks).get("revision").getAsString();

            HttpResponse<String> renamed = fixture.send(
                    "/v1/task-folders/" + folderId,
                    "PUT",
                    """
                            {"revision":"%s","name":"Fields"}
                            """.formatted(revision)
            );
            assertEquals(200, renamed.statusCode());
            JsonObject renamedFolder = object(renamed)
                    .getAsJsonArray("folders")
                    .get(0)
                    .getAsJsonObject();
            assertEquals(
                    "Fields",
                    renamedFolder.get("name").getAsString()
            );

            HttpResponse<String> deleted = fixture.send(
                    "/v1/task-folders/" + folderId,
                    "DELETE",
                    """
                            {"revision":"%s"}
                            """.formatted(object(renamed)
                                    .get("revision")
                                    .getAsString())
            );
            assertEquals(200, deleted.statusCode());
            assertEquals(0, object(deleted).getAsJsonArray("folders").size());
            JsonObject remainingTask = object(fixture.send(
                    "/v1/tasks",
                    "GET",
                    null
            )).getAsJsonArray("tasks").get(0).getAsJsonObject();
            assertTrue(remainingTask.has("folderId"));
            assertTrue(remainingTask.get("folderId").isJsonNull());
        }
    }

    @Test
    void exposesTheRegisteredTaskModulesAndTheirParameters() throws Exception {
        try (Fixture fixture = fixture()) {
            var response = fixture.send("/v1/task-modules", "GET", null);
            assertEquals(200, response.statusCode());
            JsonArray modules = object(response).getAsJsonArray("modules");
            assertEquals(V2Json.gson().toJsonTree(dev.stowling.v2.module.TaskModuleCatalog.modules()), modules);
            var collect = modules.asList().stream().map(JsonElement::getAsJsonObject)
                    .filter(module -> module.get("id").getAsString().equals("COLLECT_DROPPED_ITEMS"))
                    .findFirst().orElseThrow();
            assertEquals("area-reference", collect.getAsJsonArray("parameters").get(0)
                    .getAsJsonObject().get("kind").getAsString());
        }
    }

    @Test
    void supportsCoordinateAndTaskCrudWithRevisions() throws Exception {
        try (Fixture fixture = fixture()) {
            JsonObject first = object(fixture.send(
                    "/v1/coordinates",
                    "POST",
                    coordinate("Home", 1, 64, 2)
            ));
            JsonObject second = object(fixture.send(
                    "/v1/coordinates",
                    "POST",
                    coordinate("Mine", 40, 70, -8)
            ));
            String firstId = first.getAsJsonArray("coordinates")
                    .get(0)
                    .getAsJsonObject()
                    .get("id")
                    .getAsString();
            String secondId = second.getAsJsonArray("coordinates")
                    .get(1)
                    .getAsJsonObject()
                    .get("id")
                    .getAsString();
            String revision = second.get("revision").getAsString();
            String taskBody = task(
                    "Travel",
                    List.of(firstId, secondId)
            );

            HttpResponse<String> taskCreated = fixture.send(
                    "/v1/tasks",
                    "POST",
                    taskBody
            );
            assertEquals(201, taskCreated.statusCode());
            JsonObject taskList = object(taskCreated);
            JsonObject task = taskList.getAsJsonArray("tasks")
                    .get(0)
                    .getAsJsonObject();
            String taskId = task.get("id").getAsString();
            assertEquals(2, task.getAsJsonArray("steps").size());
            assertEquals("NORMAL", task.get("priority").getAsString());
            assertEquals(false, task.get("repeatWhenIdle").getAsBoolean());
            assertEquals(2, object(fixture.send(
                    "/v1/tasks/" + taskId,
                    "GET",
                    null
            )).getAsJsonArray("steps").size());

            HttpResponse<String> stale = fixture.send(
                    "/v1/coordinates/" + firstId,
                    "PUT",
                    """
                            {"revision":"stale","name":"Changed","x":2,"y":65,"z":3}
                            """
            );
            assertEquals(409, stale.statusCode());

            revision = taskList.get("revision").getAsString();
            HttpResponse<String> inUse = fixture.send(
                    "/v1/coordinates/" + firstId,
                    "DELETE",
                    "{\"revision\":\"" + revision + "\"}"
            );
            assertEquals(409, inUse.statusCode());
            JsonArray references = object(inUse)
                    .getAsJsonObject("error")
                    .getAsJsonArray("taskNames");
            assertEquals("Travel", references.get(0).getAsString());

            HttpResponse<String> renamed = fixture.send(
                    "/v1/coordinates/" + firstId,
                    "PUT",
                    """
                            {"revision":"%s","name":"Base","x":3,"y":66,"z":4}
                            """.formatted(revision)
            );
            assertEquals(200, renamed.statusCode());
            revision = object(renamed).get("revision").getAsString();
            assertEquals(
                    "coordinate:" + firstId,
                    object(fixture.send(
                            "/v1/tasks/" + taskId,
                            "GET",
                            null
                    )).getAsJsonArray("steps")
                            .get(0)
                            .getAsJsonObject()
                            .getAsJsonObject("parameters")
                            .get("targetRef")
                            .getAsString()
            );

            HttpResponse<String> taskDeleted = fixture.send(
                    "/v1/tasks/" + taskId,
                    "DELETE",
                    "{\"revision\":\"" + revision + "\"}"
            );
            assertEquals(200, taskDeleted.statusCode());
            revision = object(taskDeleted).get("revision").getAsString();
            assertEquals(
                    200,
                    fixture.send(
                            "/v1/coordinates/" + firstId,
                            "DELETE",
                            "{\"revision\":\"" + revision + "\"}"
                    ).statusCode()
            );
        }
    }

    @Test
    void storesTaskSettingsButRejectsRunPriorityOverride() throws Exception {
        try (Fixture fixture = fixture()) {
            JsonObject coordinates = object(fixture.send(
                    "/v1/coordinates",
                    "POST",
                    coordinate("Home", 1, 64, 2)
            ));
            String coordinateId = coordinates.getAsJsonArray("coordinates")
                    .get(0)
                    .getAsJsonObject()
                    .get("id")
                    .getAsString();
            String body = """
                    {"name":"Classify","priority":"BACKGROUND",
                    "repeatWhenIdle":true,"steps":[
                    {"moduleId":"MOVE_TO_COORDINATE","parameters":{
                    "coordinateId":"%s"}}]}
                    """.formatted(coordinateId);
            JsonObject taskList = object(fixture.send(
                    "/v1/tasks",
                    "POST",
                    body
            ));
            JsonObject task = taskList.getAsJsonArray("tasks")
                    .get(0)
                    .getAsJsonObject();

            assertEquals("BACKGROUND", task.get("priority").getAsString());
            assertTrue(task.get("repeatWhenIdle").getAsBoolean());
            var rejected = fixture.send("/v1/tasks/" + task.get("id").getAsString() + "/runs",
                    "POST", "{\"priority\":\"URGENT\"}");
            assertEquals(409, rejected.statusCode());
            assertTrue(rejected.body().contains("尚未接入"));
        }
    }

    @Test
    void storesTriggerWithoutArmingIt()
            throws Exception {
        try (Fixture fixture = fixture()) {
            JsonObject coordinates = object(fixture.send(
                    "/v1/coordinates",
                    "POST",
                    coordinate("Drops", 1, 64, 2)
            ));
            String coordinateId = coordinates.getAsJsonArray("coordinates")
                    .get(0)
                    .getAsJsonObject()
                    .get("id")
                    .getAsString();
            String body = """
                    {"name":"Pickup","priority":"NORMAL",
                    "steps":[{"moduleId":"MOVE_TO_COORDINATE",
                    "parameters":{"coordinateId":"%s"}}]}
                    """.formatted(coordinateId);

            HttpResponse<String> created = fixture.send(
                    "/v1/tasks",
                    "POST",
                    body
            );
            assertEquals(201, created.statusCode());
            String taskId = object(created)
                    .getAsJsonArray("tasks")
                    .get(0)
                    .getAsJsonObject()
                    .get("id")
                    .getAsString();
            String triggerBody = """
                    {"name":"Pickup drops","type":"DROPPED_ITEMS",
                    "targetTaskId":"%s","priority":"NORMAL",
                    "intervalTicks":20,"cooldownTicks":100,
                    "coordinateId":"%s",
                    "itemFilter":"minecraft:oak_log"}
                    """.formatted(taskId, coordinateId);
            HttpResponse<String> triggerCreated = fixture.send(
                    "/v1/task-triggers",
                    "POST",
                    triggerBody
            );
            assertEquals(201, triggerCreated.statusCode());
            JsonObject trigger = object(triggerCreated)
                    .getAsJsonArray("triggers")
                    .get(0)
                    .getAsJsonObject();
            assertEquals("DROPPED_ITEMS", trigger.get("type").getAsString());
            assertEquals(20, trigger.get("intervalTicks").getAsInt());
            assertEquals("NORMAL", trigger.get("priority").getAsString());

            JsonObject runs = object(fixture.send(
                    "/v1/task-runs",
                    "GET",
                    null
            ));
            assertTrue(runs.getAsJsonArray("triggers").isEmpty());
        }
    }

    @Test
    void supportsCacheUpdatedTriggersWithARegionReference()
            throws Exception {
        try (Fixture fixture = fixture()) {
            JsonObject coordinates = object(fixture.send(
                    "/v1/coordinates",
                    "POST",
                    coordinate("Cache", 1, 64, 2)
            ));
            String coordinateId = coordinates.getAsJsonArray("coordinates")
                    .get(0)
                    .getAsJsonObject()
                    .get("id")
                    .getAsString();
            JsonObject regions = object(fixture.send(
                    "/v1/regions",
                    "POST",
                    """
                            {"name":"Cache area","firstX":0,"firstY":64,
                            "firstZ":0,"secondX":16,"secondY":72,"secondZ":16}
                            """
            ));
            String regionId = regions.getAsJsonArray("regions")
                    .get(0)
                    .getAsJsonObject()
                    .get("id")
                    .getAsString();
            JsonObject tasks = object(fixture.send(
                    "/v1/tasks",
                    "POST",
                    """
                            {"name":"Sort cache","priority":"NORMAL","steps":[
                            {"moduleId":"MOVE_TO_COORDINATE","parameters":{
                            "coordinateId":"%s"}}]}
                            """.formatted(coordinateId)
            ));
            String taskId = tasks.getAsJsonArray("tasks")
                    .get(0)
                    .getAsJsonObject()
                    .get("id")
                    .getAsString();

            HttpResponse<String> created = fixture.send(
                    "/v1/task-triggers",
                    "POST",
                    """
                            {"name":"Sort after cache update",
                            "type":"CACHE_UPDATED","targetTaskId":"%s",
                            "priority":"URGENT","intervalTicks":20,
                            "cooldownTicks":100,"cacheRegionId":"%s"}
                            """.formatted(taskId, regionId)
            );

            assertEquals(201, created.statusCode());
            JsonObject createdBody = object(created);
            JsonObject trigger = createdBody
                    .getAsJsonArray("triggers")
                    .get(0)
                    .getAsJsonObject();
            assertEquals("CACHE_UPDATED", trigger.get("type").getAsString());
            assertEquals(regionId, trigger.get("cacheRegionId").getAsString());
            assertEquals("URGENT", trigger.get("priority").getAsString());

            String triggerId = trigger.get("id").getAsString();
            HttpResponse<String> updated = fixture.send(
                    "/v1/task-triggers/" + triggerId,
                    "PUT",
                    """
                            {"revision":"%s","name":"Sort cache again",
                            "type":"CACHE_UPDATED","targetTaskId":"%s",
                            "priority":"NORMAL","intervalTicks":40,
                            "cooldownTicks":100,"cacheRegionId":"%s"}
                            """.formatted(
                                    createdBody.get("revision").getAsString(),
                                    taskId,
                                    regionId
                            )
            );
            assertEquals(200, updated.statusCode());
            JsonObject updatedTrigger = object(updated)
                    .getAsJsonArray("triggers")
                    .get(0)
                    .getAsJsonObject();
            assertEquals(
                    "Sort cache again",
                    updatedTrigger.get("name").getAsString()
            );
        }
    }

    @Test
    void supportsOptionalCoordinateDimensionAndRadius() throws Exception {
        try (Fixture fixture = fixture()) {
            HttpResponse<String> created = fixture.send(
                    "/v1/coordinates",
                    "POST",
                    """
                            {"name":"Home","x":1,"y":64,"z":2,
                            "dimension":"minecraft:overworld","radius":4}
                            """
            );
            assertEquals(201, created.statusCode());
            JsonObject coordinate = object(created)
                    .getAsJsonArray("coordinates")
                    .get(0)
                    .getAsJsonObject();
            assertEquals(
                    "minecraft:overworld",
                    coordinate.get("dimension").getAsString()
            );
            assertEquals(4, coordinate.get("radius").getAsInt());

            String id = coordinate.get("id").getAsString();
            HttpResponse<String> disabled = fixture.send(
                    "/v1/coordinates/" + id,
                    "PUT",
                    """
                            {"revision":"%s","name":"Home","x":1,"y":64,"z":2,
                            "dimension":null,"radius":null}
                            """.formatted(object(created).get("revision").getAsString())
            );
            JsonObject updated = object(disabled)
                    .getAsJsonArray("coordinates")
                    .get(0)
                    .getAsJsonObject();
            assertTrue(updated.get("dimension").isJsonNull());
            assertTrue(updated.get("radius").isJsonNull());
        }
    }

    @Test
    void supportsRegionCrud() throws Exception {
        try (Fixture fixture = fixture()) {
            HttpResponse<String> created = fixture.send(
                    "/v1/regions",
                    "POST",
                    """
                            {"name":"Farm","firstX":0,"firstY":64,"firstZ":0,
                            "secondX":10,"secondY":70,"secondZ":10}
                            """
            );
            assertEquals(201, created.statusCode());
            JsonObject createdList = object(created);
            JsonObject region = createdList.getAsJsonArray("regions")
                    .get(0)
                    .getAsJsonObject();
            String id = region.get("id").getAsString();
            assertEquals(10, region.get("secondX").getAsInt());
            assertEquals("NORMAL", region.get("storageMode").getAsString());
            assertFalse(region.get("storageEnabled").getAsBoolean());

            HttpResponse<String> updated = fixture.send(
                    "/v1/regions/" + id,
                    "PUT",
                    """
                            {"revision":"%s","name":"Field",
                            "firstX":-5,"firstY":60,"firstZ":-5,
                            "secondX":15,"secondY":72,"secondZ":15,"storageMode":"BOX_MIXED"}
                            """.formatted(createdList.get("revision").getAsString())
            );
            assertEquals(200, updated.statusCode());
            JsonObject updatedList = object(updated);
            var fieldRegion = updatedList.getAsJsonArray("regions").get(0).getAsJsonObject();
            assertEquals("Field", fieldRegion.get("name").getAsString());
            assertEquals("BOX_MIXED", fieldRegion.get("storageMode").getAsString());
            assertTrue(fieldRegion.get("storageEnabled").getAsBoolean());
            String path = "/v1/regions/" + id;
            for (String field : List.of("", ",\"storageMode\":null")) {
                var edit = fixture.send(path, "PUT", """
                        {"revision":"%s","name":"Field","firstX":-5,"firstY":60,"firstZ":-5,
                        "secondX":15,"secondY":72,"secondZ":16%s}
                        """.formatted(updatedList.get("revision").getAsString(), field));
                assertEquals(200, edit.statusCode());
                updatedList = object(edit);
                assertEquals("BOX_MIXED", updatedList.getAsJsonArray("regions")
                        .get(0).getAsJsonObject().get("storageMode").getAsString());
            }
            var detail = object(fixture.send(path, "GET", null));
            assertEquals("BOX_MIXED", detail.get("storageMode").getAsString());
            assertTrue(detail.get("storageEnabled").getAsBoolean());
            assertEquals(detail, object(fixture.send("/v1/regions", "GET", null))
                    .getAsJsonArray("regions").get(0));

            assertEquals(
                    200,
                    fixture.send(
                            "/v1/regions/" + id,
                            "DELETE",
                            """
                                    {"revision":"%s"}
                                    """.formatted(
                                            updatedList.get("revision").getAsString()
                                    )
                    ).statusCode()
            );
        }
    }

    @Test
    void supportsExplicitRegionStorageAndLegacyModeUpdates() throws Exception {
        try (var fixture = fixture()) {
            String path = "/v1/regions";
            var request = JsonParser.parseString("""
                    {"name":"Area","firstX":0,"firstY":64,"firstZ":0,"secondX":2,"secondY":64,"secondZ":2,
                     "storageEnabled":false,"storageMode":"BOX_PURE"}
                    """).getAsJsonObject();
            var created = fixture.send(path, "POST", request.toString());
            assertEquals(201, created.statusCode(), created.body());
            var list = object(created);
            var region = list.getAsJsonArray("regions").get(0).getAsJsonObject();
            assertFalse(region.get("storageEnabled").getAsBoolean());
            assertEquals("BOX_PURE", region.get("storageMode").getAsString());
            String detail = path + "/" + region.get("id").getAsString();
            record Update(Boolean enabled, String mode, boolean expectedEnabled, String expectedMode) {}
            for (var edit : List.of(
                    new Update(null, null, false, "BOX_PURE"),
                    new Update(true, null, true, "BOX_PURE"),
                    new Update(null, "NORMAL", true, "NORMAL"),
                    new Update(false, "BOX_MIXED", false, "BOX_MIXED"),
                    new Update(null, "NORMAL", false, "NORMAL"),
                    new Update(null, "BOX_PURE", true, "BOX_PURE"))) {
                request.add("revision", list.get("revision"));
                request.remove("storageEnabled");
                request.remove("storageMode");
                if (edit.enabled() != null) request.addProperty("storageEnabled", edit.enabled());
                if (edit.mode() != null) request.addProperty("storageMode", edit.mode());
                var updated = fixture.send(detail, "PUT", request.toString());
                assertEquals(200, updated.statusCode(), updated.body());
                list = object(updated);
                var saved = list.getAsJsonArray("regions").get(0).getAsJsonObject();
                assertTrue(saved.getAsJsonPrimitive("storageEnabled").isBoolean());
                assertEquals(edit.expectedEnabled(), saved.get("storageEnabled").getAsBoolean());
                assertEquals(edit.expectedMode(), saved.get("storageMode").getAsString());
                assertEquals(saved, object(fixture.send(detail, "GET", null)));
            }
            request.remove("revision");
            request.remove("storageMode");
            request.addProperty("name", "Loose");
            request.addProperty("storageEnabled", true);
            var loose = fixture.send(path, "POST", request.toString());
            assertEquals(201, loose.statusCode(), loose.body());
            request.addProperty("name", "Legacy");
            request.remove("storageEnabled");
            request.addProperty("storageMode", "BOX_MIXED");
            var legacy = fixture.send(path, "POST", request.toString());
            assertEquals(201, legacy.statusCode(), legacy.body());
            var regions = object(fixture.send(path, "GET", null)).getAsJsonArray("regions");
            assertTrue(regions.get(1).getAsJsonObject().get("storageEnabled").getAsBoolean());
            assertEquals("NORMAL", regions.get(1).getAsJsonObject().get("storageMode").getAsString());
            assertTrue(regions.get(2).getAsJsonObject().get("storageEnabled").getAsBoolean());
            assertEquals("BOX_MIXED", regions.get(2).getAsJsonObject().get("storageMode").getAsString());
            assertEquals(regions, object(fixture.send("/v1/coordinate-resources", "GET", null)).getAsJsonArray("regions"));
            for (String view : List.of("picker", "library")) {
                var directory = object(fixture.send("/v1/coordinate-resources", "GET", null, "X-Stowling-View", view));
                assertEquals(regions, directory.getAsJsonArray("regions"));
            }
        }
    }

    @Test
    void rejectsInvalidRegionStorageFlags() throws Exception {
        try (var fixture = fixture()) {
            String path = "/v1/regions";
            var request = JsonParser.parseString("""
                    {"name":"Area","firstX":0,"firstY":64,"firstZ":0,"secondX":2,"secondY":64,"secondZ":2}
                    """).getAsJsonObject();
            var list = object(fixture.send(path, "POST", request.toString()));
            String id = list.getAsJsonArray("regions").get(0).getAsJsonObject().get("id").getAsString();
            request.addProperty("name", "Other");
            for (String invalid : List.of("null", "\"true\"", "0", "1", "{}", "[]")) {
                request.add("storageEnabled", JsonParser.parseString(invalid));
                var post = fixture.send(path, "POST", request.toString());
                assertEquals(400, post.statusCode());
                assertTrue(post.body().contains("storageEnabled"), post.body());
                request.add("revision", list.get("revision"));
                var put = fixture.send(path + "/" + id, "PUT", request.toString());
                assertEquals(400, put.statusCode());
                assertTrue(put.body().contains("storageEnabled"), put.body());
                request.remove("revision");
            }
        }
    }

    @Test
    void rejectsInvalidRegionStorageModes() throws Exception {
        try (var fixture = fixture()) {
            String path = "/v1/regions";
            String body = """
                    {"name":"Farm","firstX":0,"firstY":64,"firstZ":0,
                    "secondX":2,"secondY":64,"secondZ":2,"storageMode":%s}
                    """;
            var created = fixture.send(path, "POST", body.formatted("null"));
            assertEquals(201, created.statusCode());
            var list = object(created);
            var region = list.getAsJsonArray("regions").get(0).getAsJsonObject();
            assertEquals("NORMAL", region.get("storageMode").getAsString());
            for (String invalid : List.of("\"box_pure\"", "\"UNKNOWN\"", "1", "true", "{}", "[]")) {
                String request = body.formatted(invalid);
                var post = fixture.send(path, "POST", request);
                assertEquals(400, post.statusCode());
                assertTrue(post.body().contains("storageMode"));
                var update = JsonParser.parseString(request).getAsJsonObject();
                update.add("revision", list.get("revision"));
                var put = fixture.send(path + "/" + region.get("id").getAsString(), "PUT", update.toString());
                assertEquals(400, put.statusCode());
                assertTrue(put.body().contains("storageMode"));
            }
        }
    }

    @Test
    void rejectsUnknownModulesParametersAndCoordinates() throws Exception {
        try (Fixture fixture = fixture()) {
            JsonObject created = object(fixture.send(
                    "/v1/coordinates",
                    "POST",
                    coordinate("Home", 0, 64, 0)
            ));
            String id = created.getAsJsonArray("coordinates")
                    .get(0)
                    .getAsJsonObject()
                    .get("id")
                    .getAsString();
            String unknownModule = """
                    {"name":"Unknown","steps":[{"moduleId":"UNKNOWN",
                    "parameters":{"coordinateId":"%s"}}]}
                    """.formatted(id);
            String extraParameter = """
                    {"name":"Extra","steps":[{
                    "moduleId":"MOVE_TO_COORDINATE",
                    "parameters":{"coordinateId":"%s","radius":"3"}}]}
                    """.formatted(id);
            String missingCoordinate = """
                    {"name":"Missing","steps":[{
                    "moduleId":"MOVE_TO_COORDINATE",
                    "parameters":{"coordinateId":"%s"}}]}
                    """.formatted("00000000-0000-0000-0000-000000000000");

            assertEquals(
                    400,
                    fixture.send("/v1/tasks", "POST", unknownModule)
                            .statusCode()
            );
            assertEquals(
                    400,
                    fixture.send("/v1/tasks", "POST", extraParameter)
                            .statusCode()
            );
            assertEquals(
                    400,
                    fixture.send("/v1/tasks", "POST", missingCoordinate)
                            .statusCode()
            );
        }
    }

    @Test
    void rejectsDuplicateAndTrailingJsonFields() throws Exception {
        try (Fixture fixture = fixture()) {
            String duplicate = """
                    {"name":"Home","name":"Other","x":1,"y":64,"z":2}
                    """;
            String trailing = """
                    {"name":"Home","x":1,"y":64,"z":2} {}
                    """;

            assertEquals(
                    400,
                    fixture.send(
                            "/v1/coordinates",
                            "POST",
                            duplicate
                    ).statusCode()
            );
            assertEquals(
                    400,
                    fixture.send(
                            "/v1/coordinates",
                            "POST",
                            trailing
                    ).statusCode()
            );
        }
    }

    @Test
    void supportsCategoryZoneCrudAndListsRules() throws Exception {
        try (Fixture fixture = fixture()) {
            HttpResponse<String> created = fixture.send(
                    "/v1/category-zones",
                    "POST",
                    categoryZone("A")
            );
            assertEquals(201, created.statusCode());
            JsonObject createdBody = object(created);
            JsonObject zone = createdBody.getAsJsonArray("categoryZones")
                    .get(0)
                    .getAsJsonObject();
            String zoneId = zone.get("id").getAsString();
            JsonObject binding = zone.getAsJsonArray("bindings")
                    .get(0)
                    .getAsJsonObject();
            assertEquals(
                    7,
                    binding.getAsJsonObject("markerArea")
                            .get("firstX")
                            .getAsInt()
            );
            assertEquals(
                    "minecraft:stone_bricks",
                    binding.getAsJsonArray("ignoredMarkerBlockIds")
                            .get(0)
                            .getAsString()
            );
            JsonObject override = binding.getAsJsonArray("containerOverrides")
                    .get(0)
                    .getAsJsonObject();
            assertEquals("ADD", override.get("mode").getAsString());
            assertEquals(
                    "minecraft:oak_planks",
                    override.getAsJsonArray("itemIds")
                            .get(0)
                            .getAsString()
            );

            HttpResponse<String> rules = fixture.send(
                    "/v1/category-rules",
                    "GET",
                    null
            );
            assertEquals(200, rules.statusCode());
            assertEquals(
                    "DIRECT_BLOCK_ID",
                    object(rules).getAsJsonArray("rules")
                            .get(0)
                            .getAsJsonObject()
                            .get("id")
                            .getAsString()
            );
            assertEquals(
                    "MARKER_CONTAINER_CONTENTS",
                    object(rules).getAsJsonArray("rules")
                            .get(1)
                            .getAsJsonObject()
                            .get("id")
                            .getAsString()
            );

            String revision = createdBody.get("revision").getAsString();
            HttpResponse<String> updated = fixture.send(
                    "/v1/category-zones/" + zoneId,
                    "PUT",
                    """
                            {"revision":"%s","name":"A2","bindings":[{
                            "markerFirstX":1,"markerFirstY":2,"markerFirstZ":3,
                            "markerSecondX":1,"markerSecondY":2,"markerSecondZ":3,
                            "storageFirstX":4,"storageFirstY":5,"storageFirstZ":6,
                            "storageSecondX":4,"storageSecondY":5,"storageSecondZ":6,
                            "ruleId":"DIRECT_BLOCK_ID",
                            "ignoredMarkerBlockIds":["minecraft:glass"],
                            "containerOverrides":[{
                            "storageX":4,"storageY":5,"storageZ":6,
                            "mode":"REPLACE",
                            "itemIds":["minecraft:quartz_block"]}]}]}
                            """.formatted(revision)
            );
            assertEquals(200, updated.statusCode());
            assertEquals(
                    "A2",
                    object(updated).getAsJsonArray("categoryZones")
                            .get(0)
                            .getAsJsonObject()
                            .get("name")
                            .getAsString()
            );
        }
    }

    @Test
    void createsAutoFillCategoryZoneFromExpansionPayload() throws Exception {
        try (Fixture fixture = fixture()) {
            HttpResponse<String> response = fixture.send(
                    "/v1/category-zones",
                    "POST",
                    """
                            {"name":"Auto","bindings":[{
                            "markerFirstX":0,"markerFirstY":64,"markerFirstZ":20,
                            "markerSecondX":4,"markerSecondY":64,"markerSecondZ":20,
                            "storageFirstX":0,"storageFirstY":64,"storageFirstZ":18,
                            "storageSecondX":4,"storageSecondY":64,"storageSecondZ":18,
                            "ruleId":"DIRECT_BLOCK_ID",
                            "standingArea":{"firstX":0,"firstY":65,"firstZ":16,
                            "secondX":4,"secondY":65,"secondZ":16}}],
                            "expansion":{
                            "firstX":0,"firstY":63,"firstZ":17,
                            "secondX":24,"secondY":65,"secondZ":21,
                            "direction":"X_POSITIVE","step":10}}
                            """
            );

            assertEquals(201, response.statusCode());
            JsonObject zone = object(response).getAsJsonArray("categoryZones")
                    .get(0)
                    .getAsJsonObject();
            assertEquals(3, zone.getAsJsonArray("bindings").size());
            assertEquals(10, zone.getAsJsonArray("bindings").get(1).getAsJsonObject()
                    .getAsJsonObject("standingArea").get("firstX").getAsInt());
            assertEquals(16, zone.getAsJsonArray("bindings").get(1).getAsJsonObject()
                    .getAsJsonObject("standingArea").get("firstZ").getAsInt());
            assertEquals(
                    "X_POSITIVE",
                    zone.getAsJsonObject("expansion")
                            .get("direction")
                            .getAsString()
            );
        }
    }

    @Test
    void rejectsExecutionAndRecoveryWithoutRuntime() throws Exception {
        try (Fixture fixture = fixture()) {
            HttpResponse<String> created = fixture.send(
                    "/v1/tasks",
                    "POST",
                    """
                            {"name":"Output move","steps":[{
                            "moduleId":"MOVE_TO_COORDINATE",
                            "parameters":{"targetRef":"output:container"}}]}
                            """
            );
            assertEquals(201, created.statusCode());
            String taskId = object(created).getAsJsonArray("tasks")
                    .get(0)
                    .getAsJsonObject()
                    .get("id")
                    .getAsString();
            assertEquals(409, fixture.send("/v1/tasks/" + taskId + "/runs", "POST", "{}").statusCode());
            for (String operation : List.of("retry-interruption", "skip-interruption", "force-stop")) {
                String path = "/v1/task-runs/" + UUID.randomUUID() + "/" + operation;
                assertEquals(404, fixture.send(path, "POST", null).statusCode());
            }
        }
    }

    @Test
    void litematicaIsOptionalAndReadsOnlyOnRequest() throws Exception {
        String path = "/v1/coordinates/litematica";
        try (var fixture = fixture()) {
            var library = object(fixture.send("/v1/coordinate-resources", "GET", null, "X-Stowling-View", "library"));
            assertFalse(library.get("litematicaInstalled").getAsBoolean());
            assertEquals(409, fixture.send(path, "GET", null).statusCode());
        }
        var store = new ConfigStore(directory.resolve("stowling.json"));
        var service = new V2ControlServiceImpl(store, List::of);
        var server = V2ControlServer.loopback(service, 0);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        server.setLitematicaSelection(() -> {
            reads.incrementAndGet();
            return new dev.stowling.v2.model.AreaBounds(-37, -43, 82, -25, -43, 92);
        });
        try (var fixture = new Fixture(server)) {
            var library = object(fixture.send("/v1/coordinate-resources", "GET", null, "X-Stowling-View", "library"));
            assertTrue(library.get("litematicaInstalled").getAsBoolean());
            assertEquals(0, reads.get());
            var area = object(fixture.send(path, "GET", null));
            assertEquals(-37, area.get("firstX").getAsInt());
            assertEquals(92, area.get("secondZ").getAsInt());
            assertEquals(1, reads.get());
        }
    }

    private Fixture fixture() throws IOException {
        ConfigStore store = new ConfigStore(directory.resolve("stowling.json"));
        store.loadOrReset();
        V2ControlService service = new V2ControlServiceImpl(
                store, List::of
        );
        return new Fixture(V2ControlServer.loopback(service, 0));
    }

    private static String coordinate(
            String name,
            int x,
            int y,
            int z
    ) {
        return """
                {"name":"%s","x":%d,"y":%d,"z":%d}
                """.formatted(name, x, y, z);
    }

    private static String task(String name, List<String> coordinateIds) {
        StringBuilder steps = new StringBuilder();
        for (int index = 0; index < coordinateIds.size(); index++) {
            if (index > 0) {
                steps.append(',');
            }
            steps.append("""
                    {"moduleId":"MOVE_TO_COORDINATE","parameters":{
                    "coordinateId":"%s"}}
                    """.formatted(coordinateIds.get(index)));
        }
        return """
                {"name":"%s","steps":[%s]}
                """.formatted(name, steps);
    }

    private static String categoryZone(String name) {
        return """
                {"name":"%s","bindings":[{
                "markerFirstX":7,"markerFirstY":-34,"markerFirstZ":7,
                "markerSecondX":18,"markerSecondY":-34,"markerSecondZ":7,
                "storageFirstX":7,"storageFirstY":-34,"storageFirstZ":5,
                "storageSecondX":18,"storageSecondY":-34,"storageSecondZ":6,
                "ruleId":"DIRECT_BLOCK_ID",
                "ignoredMarkerBlockIds":["minecraft:stone_bricks"],
                "containerOverrides":[{
                "storageX":8,"storageY":-34,"storageZ":5,
                "mode":"ADD",
                "itemIds":["minecraft:oak_planks"]}]}]}
                """.formatted(name);
    }

    private static JsonObject object(HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    static final class Fixture implements AutoCloseable {
        private final HttpClient client = HttpClient.newHttpClient();
        private final V2ControlServer server;
        private final String base;

        private Fixture(V2ControlService service) throws IOException {
            this(new V2ControlServer(new InetSocketAddress("127.0.0.1", 0), service));
        }

        Fixture(V2ControlServer server) throws IOException {
            this.server = server;
            server.start();
            base = "http://127.0.0.1:" + server.localAddress().getPort();
        }

        HttpResponse<String> send(
                String path,
                String method,
                String body,
                String... headers
        ) throws IOException, InterruptedException {
            HttpRequest.Builder request = HttpRequest.newBuilder(
                            URI.create(base + path))
                    .header("Accept", "application/json");
            if (headers.length > 0) {
                request.headers(headers);
            }
            if (body != null) {
                request.header("Content-Type", "application/json");
            }
            switch (method) {
                case "GET" -> request.method("GET", bodyPublisher(body));
                case "POST" -> request.POST(bodyPublisher(body));
                case "PUT" -> request.PUT(bodyPublisher(body));
                case "DELETE" -> request.method(
                        "DELETE",
                        bodyPublisher(body)
                );
                case "PATCH" -> request.method(
                        "PATCH",
                        bodyPublisher(body)
                );
                default -> throw new IllegalArgumentException(
                        "unsupported test method: " + method
                );
            }
            return client.send(
                    request.build(),
                    HttpResponse.BodyHandlers.ofString()
            );
        }

        private static HttpRequest.BodyPublisher bodyPublisher(String body) {
            return body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body);
        }

        @Override
        public void close() {
            server.close();
        }
    }
}
