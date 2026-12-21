package dev.stowling.v2.api;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.control.V2ControlServiceImpl;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.TaskRunManager;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CraftRestockApiTest {
    @TempDir Path directory;
    final CoordinatePoint point = new CoordinatePoint(UUID.randomUUID(), "工作台", 4, 64, 8);
    final RegionDefinition region = new RegionDefinition(UUID.randomUUID(), "工房", 0, 64, 0, 8, 65, 8);
    final CategoryZoneDefinition first = zone("成品区", 10);
    final CategoryZoneDefinition second = zone("备用区", 20);
    final String coordinateRef = "coordinate:" + point.id();
    final String regionRef = "region:" + region.id();
    final String warehouseRef = "warehouse:" + UUID.randomUUID();
    final TaskRunManager runs = new TaskRunManager(new V2ControlServerTest.FailedNavigation());
    ConfigStore store;
    V2ControlServiceImpl service;

    private static CategoryZoneDefinition zone(String name, int x) {
        return new CategoryZoneDefinition(UUID.randomUUID(), name, List.of(new CategoryBindingDefinition(
                UUID.randomUUID(), new AreaBounds(x,64,0,x,64,0), new AreaBounds(x,64,1,x,64,1), "DIRECT_BLOCK_ID")));
    }

    @BeforeEach void setup() {
        store = new ConfigStore(directory.resolve("config.json"));
        var catalog = CoordinateCatalog.EMPTY.editWarehouse(ResourceReference.parse(warehouseRef).uuid(),
                "木料", List.of(regionRef));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(point), List.of(),
                List.of(region), List.of(first, second)).withCoordinateCatalog(catalog);
        store.save(store.loadOrReset().revision(), config);
        service = new V2ControlServiceImpl(store, runs, List::of);
    }

    private JsonObject request() {
        var body = JsonParser.parseString("""
                {"steps":[{"kind":"ACTION","moduleId":"AUTO_CRAFT_RESTOCK","parameters":{}}]}
                """).getAsJsonObject();
        var params = params(body);
        params.addProperty("targetRefs", V2Json.gson().toJson(List.of("category-zone:" + second.id(),
                "category-zone:" + first.id())));
        params.addProperty("sources", V2Json.gson().toJson(List.of(
                Map.of("kind", "CHEST", "ref", coordinateRef), Map.of("kind", "WAREHOUSE", "ref", warehouseRef),
                Map.of("kind", "REGION", "ref", regionRef), Map.of("kind", "CATEGORY_ZONE", "ref", "category-zone:" + first.id()))));
        params.addProperty("workAreaRef", regionRef);
        params.addProperty("emptyBoxSourceRef", regionRef);
        return body;
    }

    private static JsonObject params(JsonObject body) {
        return body.getAsJsonArray("steps").get(0).getAsJsonObject().getAsJsonObject("parameters");
    }

    private V2ControlServerTest.Fixture server() throws Exception {
        return new V2ControlServerTest.Fixture(new V2ControlServer(new InetSocketAddress("127.0.0.1", 0), service));
    }

    private static JsonObject send(V2ControlServerTest.Fixture http, String method, String path,
            JsonObject body, int status) throws Exception {
        var response = http.send(path, method, body == null ? null : body.toString());
        assertEquals(status, response.statusCode(), response.body());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static JsonObject revision(JsonObject response) {
        var request = new JsonObject();
        request.add("revision", response.get("revision"));
        return request;
    }

    @Test void servesRestockScriptAndListsItsTaskModule() throws Exception {
        try (var http = server()) {
            var script = http.send("/craft-restock-ui.js", "GET", null);
            assertEquals(200, script.statusCode());
            assertTrue(script.headers().firstValue("Content-Type").orElse("").contains("javascript"));
            assertTrue(script.body().contains("StowlingCraftRestockModel"));

            var modules = send(http, "GET", "/v1/task-modules", null, 200).getAsJsonArray("modules");
            assertTrue(modules.asList().stream().anyMatch(module -> TaskDefinition.AUTO_CRAFT_RESTOCK
                    .equals(module.getAsJsonObject().get("id").getAsString())));
        }
    }

    @Test void scopedAccountsUseTheRestockTaskPermission() {
        var module = WebPermissions.Module.resolveTaskModule(TaskDefinition.AUTO_CRAFT_RESTOCK);
        assertEquals("auto_craft_restock", module.id);
        var grants = WebPermissions.parse(JsonParser.parseString("""
                {"tasks":{"auto_craft_restock":"run"}}
                """).getAsJsonObject());
        assertTrue(grants.allows(module, "view"));
        assertTrue(grants.allows(module, "run"));
        assertFalse(grants.allows(module, "edit"));
        assertFalse(new WebPermissions(Map.of(), Map.of("refresh_cache", "edit")).allows(module, "view"));
    }

    @Test void legacyResultConstructorsAndJsonDefaultToEmptyNames() {
        var routes = new CraftRestockResult.Destinations(Map.of(), Map.of(), Map.of(), Map.of());
        var old = new CraftRestockResult(UUID.randomUUID(), 1000, "旧结果", Map.of(), false, false,
                0, routes, routes, List.of());
        assertEquals(Map.of(), old.itemNames());
        var previous = new CraftRestockResult(old.runId(), 1000, old.summary(), Map.of(), false, false,
                0, routes, routes, List.of(), Map.of("minecraft:stone", 3), List.of());
        assertEquals(Map.of(), previous.itemNames());
        var json = V2Json.gson().toJsonTree(previous).getAsJsonObject();
        json.remove("itemNames");
        assertEquals(previous, V2Json.gson().fromJson(json, CraftRestockResult.class));
    }

    @Test void settingsAndLatestResultSurviveEditAndReload() throws Exception {
        try (var http = server()) {
            var body = request();
            var created = send(http, "POST", "/v1/tasks", body, 201);
            UUID id = UUID.fromString(created.get("taskId").getAsString());
            String path = "/v1/tasks/" + id;
            var saved = send(http, "GET", path, null, 200);
            assertEquals(params(body), params(saved));
            assertTrue(saved.get("lastRestockResult").isJsonNull());
            var decoded = CraftRestockConfig.from(service.task(id).steps().getFirst().parameters());
            assertEquals(List.of(second.id(), first.id()), decoded.targets().stream().map(ResourceReference::uuid).toList());
            assertEquals(3, decoded.maxBoxes());
            assertEquals(9, decoded.totalBoxes());
            assertFalse(decoded.refreshOnStart());
            var legacy = new java.util.HashMap<>(service.task(id).steps().getFirst().parameters());
            legacy.put("refreshMinutes", "45");
            assertFalse(CraftRestockConfig.from(legacy).refreshOnStart());
            assertFalse(decoded.continuous());
            assertTrue(decoded.boxStages().isEmpty());
            assertEquals(regionRef, decoded.emptyBoxSource().encode());
            assertEquals(coordinateRef, decoded.sources().getFirst().ref().encode());
            assertEquals(4, decoded.sources().size());

            var routes = new CraftRestockResult.Destinations(Map.of("minecraft:stone", 2),
                    Map.of("minecraft:stone", 7), Map.of(), Map.of("minecraft:stone", 1));
            var names = Map.of("minecraft:stone", "石头", "minecraft:bucket", "桶", "minecraft:quartz", "下界石英");
            var result = new CraftRestockResult(UUID.randomUUID(), 1000, "补了两盒石头",
                    Map.of("minecraft:stone", 2), true, true, 1, routes,
                    new CraftRestockResult.Destinations(Map.of(), Map.of(), Map.of("minecraft:bucket", 1), Map.of()),
                    List.of(new CraftRestockResult.SkippedTarget(first.id(), "minecraft:quartz", "缺原料")),
                    Map.of("minecraft:stone", 3456), List.of(), names);
            store.recordRestockResult(id, result);
            var older = new CraftRestockResult(UUID.randomUUID(), 999, "上一轮", Map.of(), false, false,
                    0, routes, routes, List.of());
            store.recordRestockResult(id, older);
            var listed = send(http, "GET", "/v1/tasks", null, 200);
            assertEquals(V2Json.gson().toJsonTree(result), listed.getAsJsonArray("tasks").get(0)
                    .getAsJsonObject().get("lastRestockResult"));
            var params = params(body);
            params.remove("workAreaRef");
            for (var key : List.of("craftingTableRef", "stonecutterRef", "craftingStandRef", "stonecutterStandRef"))
                params.addProperty(key, coordinateRef);
            params.addProperty("boxPlacementAreaRef", regionRef);
            params.addProperty("maxBoxes", "5");
            params.addProperty("totalBoxes", "8");
            params.addProperty("refreshOnStart", "true");
            params.addProperty("continuous", "true");
            params.addProperty("boxStages", "[1,3,9,27]");
            params.addProperty("emptyBoxSourceRef", coordinateRef);
            params.addProperty("overflowRef", warehouseRef);
            body.add("revision", listed.get("revision"));
            var edited = send(http, "PUT", path, body, 200);
            var task = new ConfigStore(directory.resolve("config.json")).read().config().tasks().getFirst();
            assertEquals(5, CraftRestockConfig.from(task.steps().getFirst().parameters()).maxBoxes());
            assertEquals(8, CraftRestockConfig.from(task.steps().getFirst().parameters()).totalBoxes());
            assertTrue(CraftRestockConfig.from(task.steps().getFirst().parameters()).refreshOnStart());
            assertTrue(CraftRestockConfig.from(task.steps().getFirst().parameters()).continuous());
            assertEquals(List.of(1,3,9,27), CraftRestockConfig.from(task.steps().getFirst().parameters()).boxStages());
            assertEquals(result, task.lastRestockResult());
            var detail = send(http, "GET", path, null, 200);
            assertEquals(params, params(detail));
            var json = detail.getAsJsonObject("lastRestockResult");
            assertEquals(V2Json.gson().toJsonTree(names), json.get("itemNames"));
            assertEquals(result, V2Json.gson().fromJson(json, CraftRestockResult.class));
            send(http, "DELETE", path, revision(edited), 200);
            send(http, "GET", path, null, 404);
        }
    }

    @Test void legacyExplicitSourcesKeepTheirOrderWithoutGlobalFallback() {
        var params = Map.of("targetRefs", "[\"category-zone:" + first.id() + "\"]", "workAreaRef", regionRef,
                "sources", V2Json.gson().toJson(List.of(Map.of("kind", "ROBOT_WAREHOUSE"),
                        Map.of("kind", "ROBOT_WAREHOUSE", "ref", warehouseRef),
                        Map.of("kind", "ROBOT_WAREHOUSE", "ref", coordinateRef),
                        Map.of("kind", "ROBOT_WAREHOUSE", "ref", regionRef),
                        Map.of("kind", "CATEGORY_ZONE", "ref", "category-zone:" + second.id()))));
        var sources = CraftRestockConfig.from(params).sources();
        assertEquals(List.of("WAREHOUSE", "CHEST", "REGION", "CATEGORY_ZONE"),
                sources.stream().map(s -> s.kind().name()).toList());
        assertEquals(List.of(warehouseRef, coordinateRef, regionRef, "category-zone:" + second.id()),
                sources.stream().map(s -> s.ref().encode()).toList());
    }

    @Test void savedGlobalOnlyTaskCanBeLoadedAndRepairedButCannotRunUntilThen() throws Exception {
        var snapshot = store.read();
        var config = snapshot.config();
        var step = TaskStep.action(UUID.randomUUID(), TaskDefinition.AUTO_CRAFT_RESTOCK, Map.of(
                "targetRefs", "[\"category-zone:" + first.id() + "\"]", "workAreaRef", regionRef,
                "sources", "[{\"kind\":\"ROBOT_WAREHOUSE\"}]"));
        var task = new TaskDefinition(UUID.randomUUID(), "自动合成补货", List.of(step));
        store.save(snapshot.revision(), new AppConfig(config.schemaVersion(), config.coordinates(), List.of(task),
                config.regions(), config.categoryZones()).withCoordinateCatalog(config.coordinateCatalog()));
        var loaded = new ConfigStore(directory.resolve("config.json")).loadOrReset().config();
        var saved = loaded.tasks().getFirst().steps().getFirst();
        var error = assertThrows(IllegalArgumentException.class, () -> new TaskAreaSelection(loaded).resolve(saved));
        assertTrue(error.getMessage().contains("重新选择原材料来源"));
        try (var http = server()) {
            var body = request();
            body.addProperty("revision", store.read().revision());
            send(http, "PUT", "/v1/tasks/" + task.id(), body, 200);
            assertEquals(4, CraftRestockConfig.from(service.task(task.id()).steps().getFirst().parameters()).sources().size());
        }
    }

    @Test void missingEmptyBoxSourceKeepsOldTaskEditableButBlocksExecutionUntilRepaired() throws Exception {
        var snapshot = store.read();
        var config = snapshot.config();
        var step = TaskStep.action(UUID.randomUUID(), TaskDefinition.AUTO_CRAFT_RESTOCK, Map.of(
                "targetRefs", "[\"category-zone:" + first.id() + "\"]", "workAreaRef", regionRef,
                "sources", "[{\"kind\":\"REGION\",\"ref\":\"" + regionRef + "\"}]", "maxBoxes", "3"));
        var task = new TaskDefinition(UUID.randomUUID(), "自动合成补货", List.of(step));
        store.save(snapshot.revision(), new AppConfig(config.schemaVersion(), config.coordinates(), List.of(task),
                config.regions(), config.categoryZones()).withCoordinateCatalog(config.coordinateCatalog()));
        var loaded = new ConfigStore(directory.resolve("config.json")).loadOrReset().config();
        var saved = loaded.tasks().getFirst().steps().getFirst();
        assertEquals(step.parameters(), saved.parameters());
        var error = assertThrows(IllegalArgumentException.class, () -> new TaskAreaSelection(loaded).resolve(saved));
        assertTrue(error.getMessage().contains("打包空盒来源"));
        try (var http = server()) {
            var body = request();
            body.addProperty("revision", store.read().revision());
            body.getAsJsonArray("steps").get(0).getAsJsonObject().add("parameters", V2Json.gson().toJsonTree(saved.parameters()));
            params(body).addProperty("emptyBoxSourceRef", coordinateRef);
            send(http, "PUT", "/v1/tasks/" + task.id(), body, 200);
            var repaired = new TaskAreaSelection(store.read().config()).resolve(service.task(task.id()).steps().getFirst());
            assertEquals(coordinateRef, repaired.parameters().get("emptyBoxSourceRef"));
            assertEquals("3", repaired.parameters().get("maxBoxes"));
        }
    }

    @Test void invalidSettingsAreRejectedBeforeSaving() throws Exception {
        String missing = UUID.randomUUID().toString();
        String[][] cases = {
            {"boxStages", "[]", "阶段盒数"}, {"boxStages", "[9,9]", "阶段盒数"},
            {"boxStages", "[1.5]", "阶段盒数"}, {"boxStages", "[0,2]", "阶段盒数"},
            {"sources", "[{\"kind\":\"ROBOT_WAREHOUSE\"}]", "重新选择原材料来源"},
            {"sources", "[{\"kind\":\"CHEST\"}]", "来源"},
            {"targetRefs", null, "目标"}, {"sources", "[]", "来源"}, {"workAreaRef", null, "工作区"},
            {"refreshOnStart", "sometimes", "refreshOnStart"}, {"refreshMinutes", "0", "refreshMinutes"}, {"refreshMinutes", "1.5", "refreshMinutes"},
            {"totalBoxes", "0", "totalBoxes"}, {"totalBoxes", "1.5", "totalBoxes"},
            {"maxBoxes", "0", "maxBoxes"}, {"maxBoxes", "-1", "maxBoxes"}, {"maxBoxes", "1.5", "maxBoxes"},
            {"targetRefs", "[\"category-zone:" + missing + "\"]", "分类区不存在"},
            {"sources", "[{\"kind\":\"CHEST\",\"ref\":\"coordinate:" + missing + "\"}]", "coordinate:" + missing},
            {"sources", "[{\"kind\":\"WAREHOUSE\",\"ref\":\"warehouse:" + missing + "\"}]", "仓库不存在"},
            {"sources", "[{\"kind\":\"REGION\",\"ref\":\"" + coordinateRef + "\"}]", "来源"},
            {"workAreaRef", "region:" + missing, "region:" + missing},
            {"boxPlacementAreaRef", "region:" + missing, "region:" + missing},
            {"emptyBoxSourceRef", null, "打包空盒来源"}, {"emptyBoxSourceRef", "  ", "打包空盒来源"},
            {"emptyBoxSourceRef", warehouseRef, "emptyBoxSourceRef"}, {"emptyBoxSourceRef", "region:" + missing, "region:" + missing},
            {"overflowRef", "warehouse:" + missing, "仓库不存在"}, {"stonecutterStandRef", coordinateRef, "站位"}
        };
        try (var http = server()) {
            for (var example : cases) {
                var body = request();
                if (example[1] == null) params(body).remove(example[0]);
                else params(body).addProperty(example[0], example[1]);
                var error = send(http, "POST", "/v1/tasks", body, 400).getAsJsonObject("error");
                assertEquals("invalid_request", error.get("code").getAsString());
                assertTrue(error.get("message").getAsString().contains(example[2]), error.toString());
            }
            assertTrue(service.tasks().tasks().isEmpty());
        }
    }

    @Test void schedulesManualQueueCancellationAndUnavailableStorageUseGenericRoutes() throws Exception {
        try (var http = server()) {
            var body = request();
            body.add("schedule", JsonParser.parseString("{\"mode\":\"INTERVAL\",\"intervalMinutes\":15}"));
            var created = send(http, "POST", "/v1/tasks", body, 201);
            String id = created.get("taskId").getAsString();
            String path = "/v1/tasks/" + id;
            assertTrue(created.getAsJsonArray("enabledSchedules").isEmpty());
            var enabled = send(http, "POST", path + "/start", revision(created), 200);
            assertTrue(enabled.get("scheduleEnabled").getAsBoolean());
            assertFalse(enabled.get("nextAt").isJsonNull());
            assertTrue(send(http, "GET", "/v1/task-runs", null, 200).getAsJsonArray("queue").isEmpty());
            var stopped = send(http, "POST", path + "/stop", revision(enabled), 200);
            assertFalse(stopped.get("scheduleEnabled").getAsBoolean());

            body.add("revision", stopped.get("revision"));
            body.add("schedule", JsonParser.parseString("{\"mode\":\"DAILY\",\"time\":\"04:30\",\"zoneId\":\"Asia/Shanghai\"}"));
            var daily = send(http, "PUT", path, body, 200);
            assertEquals("04:30", daily.getAsJsonObject("schedules").getAsJsonObject(id).get("time").getAsString());
            body.add("revision", daily.get("revision"));
            body.add("schedule", JsonParser.parseString("{\"mode\":\"MANUAL\"}"));
            assertFalse(send(http, "PUT", path, body, 200).getAsJsonObject("schedules").has(id));

            var other = send(http, "POST", "/v1/tasks", request(), 201).get("taskId").getAsString();
            var active = send(http, "POST", "/v1/tasks/" + other + "/runs", null, 202);
            assertEquals("RUNNING", active.get("state").getAsString());
            var queued = send(http, "POST", path + "/runs", null, 202);
            assertEquals("QUEUED", queued.get("state").getAsString());
            assertEquals(queued.get("runId"), send(http, "POST", path + "/runs", null, 202).get("runId"));
            var queue = send(http, "GET", "/v1/task-runs", null, 200).getAsJsonArray("queue");
            assertEquals(1, queue.size());
            assertEquals(queued.get("runId"), queue.get(0).getAsJsonObject().get("runId"));
            String run = "/v1/task-runs/" + queued.get("runId").getAsString();
            send(http, "POST", run + "/cancel", null, 200);
            assertEquals("CANCELLED", send(http, "GET", run, null, 200).get("state").getAsString());
            for (int i = 0; i < 5; i++) runs.tick();
            var pending = send(http, "GET", "/v1/task-runs/" + active.get("runId").getAsString(), null, 200);
            assertEquals("FAILED", pending.get("state").getAsString());
            assertTrue(pending.get("message").getAsString().contains("当前环境不支持自动合成补货"), pending.toString());
        }
    }
}
