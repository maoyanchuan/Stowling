package dev.stowling.v2.api;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.config.StartupConfiguration.Issue;
import dev.stowling.v2.control.CategoryBindingRequest;
import dev.stowling.v2.control.CategoryZoneRequest;
import dev.stowling.v2.control.V2ControlServiceImpl;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.runtime.TaskRunManager;
import dev.stowling.v2.runtime.TaskRunState;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebAuthControlServerTest {
    private static final String SESSION = "/v1/auth/session";
    private static final String SETUP = "/v1/auth/setup";
    private static final String LOGIN = "/v1/auth/login";
    private static final String LOGOUT = "/v1/auth/logout";
    private static final String USERS = "/v1/admin/users";
    private static final String STATUS = "/v1/status";
    private static final String TASKS = "/v1/tasks";
    private static final String GUEST_PASSWORD = "guest-password";
    private static final String OWNER = credentials("Owner", "owner-password");

    @TempDir Path directory;
    private V2ControlServerTest.Fixture http;
    private TaskRunManager runs;
    private V2ControlServiceImpl service;
    private String admin;
    private String guest;
    private String guestPath;
    private final UUID point = UUID.randomUUID();
    private final UUID region = UUID.randomUUID();

    private Path file() { return directory.resolve("stowling-web-auth.json"); }

    private void start(boolean enabled, boolean recovery) throws Exception {
        if (enabled) Files.writeString(file(), "{\"enabled\":true,\"users\":[]}");
        open(WebAuthStore.load(directory), recovery);
    }

    private void open(WebAuthStore auth, boolean recovery) throws Exception {
        if (recovery) {
            http = new V2ControlServerTest.Fixture(V2ControlServer.recovery(List.of(
                    new Issue(directory.resolve("stowling.json").toString(), "private error")), 0, auth));
        } else {
            var configs = new ConfigStore(directory.resolve("stowling.json"));
            var snapshot = configs.loadOrReset();
            configs.save(snapshot.revision(), new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION,
                    List.of(new CoordinatePoint(point, "Home", 1, 64, 0)), List.of(),
                    List.of(new RegionDefinition(region, "Cache", 0, 64, 0, 2, 64, 2))));
            runs = new TaskRunManager(new V2ControlServerTest.FailedNavigation());
            service = new V2ControlServiceImpl(configs, runs, List::of);
            http = new V2ControlServerTest.Fixture(V2ControlServer.loopback(service, 0, auth, runs));
        }
    }

    @AfterEach void close() { if (http != null) http.close(); }

    private static String credentials(String name, String password) {
        return json(Map.of("username", name, "password", password));
    }

    private static String json(Object data) { return V2Json.gson().toJson(data); }

    private HttpResponse<String> send(String cookie, String method, String path, String body) throws Exception {
        return cookie == null ? http.send(path, method, body, "X-Stowling-Client", "web")
                : http.send(path, method, body, "Cookie", cookie, "X-Stowling-Client", "web");
    }

    private static JsonObject result(HttpResponse<String> response, int status) {
        assertEquals(status, response.statusCode(), response.body());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static void error(HttpResponse<String> response, int status, String code) {
        assertEquals(code, result(response, status).getAsJsonObject("error").get("code").getAsString());
    }

    private static String header(HttpResponse<String> response, String name) {
        return response.headers().firstValue(name).orElseThrow();
    }

    private static String cookie(HttpResponse<String> response, int status) {
        assertTrue(result(response, status).get("authenticated").getAsBoolean());
        return header(response, "Set-Cookie").split(";")[0];
    }

    private void setup() throws Exception { admin = cookie(send(null, "POST", SETUP, OWNER), 201); }

    private void friend(Map<String, ?> permissions) throws Exception {
        guestPath = USERS + "/" + result(send(admin, "POST", USERS, json(Map.of(
                "username", "Friend", "password", GUEST_PASSWORD, "permissions", permissions,
                "note", "测试账号", "enabled", true, "admin", false))), 201).get("id").getAsString();
        guest = loginGuest();
    }

    private String loginGuest() throws Exception {
        return cookie(send(null, "POST", LOGIN, credentials("friend", GUEST_PASSWORD)), 200);
    }

    private void update(Map<String, ?> fields) throws Exception {
        result(send(admin, "PUT", guestPath, json(fields)), 200);
    }

    @Test void syncVersionsUsesSessionAndFiltersEveryDomain() throws Exception {
        String path = "/v1/sync-versions";
        start(true, false);
        error(send(null, "GET", path, null), 401, "auth_required");
        setup();
        var initial = result(send(admin, "GET", path, null), 200);
        assertFalse(initial.get("active").getAsBoolean());
        var versions = initial.getAsJsonObject("versions");
        assertEquals(Set.of("runtime", "anomalies", "diagnostics", "scans", "backpack", "warehouse",
                "config", "auth"), versions.keySet());
        assertEquals(initial, result(send(admin, "GET", path, null), 200));
        friend(Map.of("pages", Map.of("backpack", "view")));
        assertEquals(Set.of("auth", "backpack"), result(send(guest, "GET", path, null), 200)
                .getAsJsonObject("versions").keySet());
        update(Map.of("permissions", Map.of("pages", Map.of("dashboard", "view", "storage", "view"))));
        assertEquals(Set.of("auth", "runtime", "anomalies", "warehouse"), result(send(guest, "GET", path, null), 200)
                .getAsJsonObject("versions").keySet());
        update(Map.of("permissions", Map.of("pages", Map.of("coordinates", "view"))));
        assertEquals(Set.of("auth", "scans", "config"), result(send(guest, "GET", path, null), 200)
                .getAsJsonObject("versions").keySet());
        update(Map.of("permissions", Map.of("tasks", Map.of("move", "view"))));
        var allowed = result(send(guest, "GET", path, null), 200).getAsJsonObject("versions");
        assertEquals(Set.of("auth", "runtime", "diagnostics", "scans", "config"), allowed.keySet());
        assertTrue(allowed.get("auth").getAsLong() > versions.get("auth").getAsLong());
        update(Map.of("enabled", false));
        error(send(guest, "GET", path, null), 401, "auth_required");
    }

    @Test void initializesDisabledAndPreservesExistingResponses() throws Exception {
        start(false, false);
        assertEquals(JsonParser.parseString("{\"enabled\":false,\"users\":[]}"),
                JsonParser.parseString(Files.readString(file())));
        assertEquals(JsonParser.parseString("{\"enabled\":false,\"setupRequired\":false,\"authenticated\":false}"),
                result(http.send(SESSION, "GET", null), 200));
        assertFalse(result(http.send(STATUS, "GET", null), 200).has("auth"));
        assertEquals(200, http.send("/tasks.html", "GET", null).statusCode());
        assertEquals(201, http.send("/v1/coordinates", "POST",
                "{\"name\":\"Open\",\"x\":0,\"y\":70,\"z\":0}").statusCode());
        for (String page : List.of("/login.html", "/accounts.html")) {
            var response = http.send(page, "GET", null);
            assertEquals(302, response.statusCode());
            assertEquals("/index.html", header(response, "Location"));
        }
    }

    @Test void servesLoginPageToAnonymousUsersAndAccountsPageToAdministrators() throws Exception {
        start(true, false);
        setup();
        var loginPage = http.send("/login.html", "GET", null);
        assertEquals(200, loginPage.statusCode());
        assertEquals("text/html", header(loginPage, "Content-Type").split(";", 2)[0]);

        admin = cookie(send(null, "POST", LOGIN, OWNER), 200);
        assertEquals(200, send(admin, "GET", "/accounts.html", null).statusCode());
    }

    @Test void invalidConfigurationFailsClosedAndFailedSaveDoesNotGrantAccess() throws Exception {
        for (var invalid : List.of("broken", "{}", "{\"enabled\":\"false\",\"users\":[]}",
                "{\"enabled\":true,\"enabled\":false,\"users\":[]}")) {
            Files.writeString(file(), invalid);
            assertThrows(IOException.class, () -> WebAuthStore.load(directory));
            assertEquals(invalid, Files.readString(file()));
        }
        start(true, false);
        setup();
        friend(Map.of());
        Files.move(file(), directory.resolve("saved.json"));
        Files.createDirectory(file());
        assertEquals(500, send(admin, "PUT", guestPath, "{\"admin\":true}").statusCode());
        error(send(guest, "GET", USERS, null), 403, "forbidden");
    }

    @Test void setupLoginLogoutAndCsrfWorkOnLoopback() throws Exception {
        start(true, false);
        var initial = result(http.send(SESSION, "GET", null), 200);
        assertTrue(initial.get("setupRequired").getAsBoolean());
        assertTrue(initial.get("user").isJsonNull());
        var denied = http.send(STATUS, "GET", null);
        error(denied, 401, "auth_required");
        assertTrue(result(denied, 401).get("setupRequired").getAsBoolean());
        for (var path : List.of("/", "/index.html", "/tasks.html", "/coordinates.html", "/category-zones.html",
                "/backpack.html", "/storage.html", "/accounts.html")) {
            var response = http.send(path, "GET", null);
            assertEquals(302, response.statusCode(), path);
            assertEquals("/login.html", header(response, "Location"));
        }
        assertEquals(200, http.send("/common.js", "GET", null).statusCode());
        error(http.send("/tasks.js", "GET", null), 401, "auth_required");
        error(http.send("/accounts.js", "GET", null), 401, "auth_required");
        for (var path : List.of(SETUP, LOGIN, LOGOUT)) error(http.send(path, "POST", OWNER), 403, "csrf_required");
        var created = http.send(SETUP, "POST", OWNER, "X-Stowling-Client", "web", "X-Forwarded-Proto", "https");
        admin = cookie(created, 201);
        assertEquals(43, admin.substring("stowling_session=".length()).length());
        assertEquals(admin + "; Path=/; HttpOnly; SameSite=Lax; Max-Age=604800; Secure", header(created, "Set-Cookie"));
        assertFalse(result(created, 201).get("setupRequired").getAsBoolean());
        assertFalse(Files.readString(file()).contains("owner-password"));
        error(send(null, "POST", SETUP, OWNER), 403, "setup_completed");
        assertFalse(result(send(null, "GET", STATUS, null), 401).get("setupRequired").getAsBoolean());
        for (var method : List.of("POST", "PUT", "DELETE", "PATCH")) {
            error(http.send(TASKS, method, "{}", "Cookie", admin), 403, "csrf_required");
        }
        var out = send(admin, "POST", LOGOUT, null);
        assertEquals(200, out.statusCode());
        assertTrue(header(out, "Set-Cookie").contains("Max-Age=0"));
        error(send(admin, "GET", STATUS, null), 401, "auth_required");
        for (int i = 0; i < 8; i++) {
            error(send(null, "POST", LOGIN, credentials(i % 2 == 0 ? "Owner" : "OWNER", "incorrect")),
                    401, "invalid_credentials");
        }
        error(send(null, "POST", LOGIN, OWNER), 429, "rate_limited");
        for (int i = 0; i < 56; i++) {
            error(send(null, "POST", LOGIN, credentials("unknown-" + i, "incorrect")), 401, "invalid_credentials");
        }
        error(send(null, "POST", LOGIN, credentials("another", "incorrect")), 429, "rate_limited");
        close();
        open(WebAuthStore.load(directory), true);
        var restored = send(null, "POST", LOGIN, OWNER);
        cookie(restored, 200);
        assertFalse(header(restored, "Set-Cookie").contains("Secure"));
    }

    @Test void accountChangesApplyToAllSessionsAndProtectAdministrators() throws Exception {
        start(true, false);
        setup();
        String ownerPath = USERS + "/" + result(send(admin, "GET", SESSION, null), 200)
                .getAsJsonObject("user").get("id").getAsString();
        error(send(admin, "PUT", ownerPath, "{\"admin\":false}"), 409, "last_admin_protected");
        error(send(admin, "PUT", ownerPath, "{\"enabled\":false}"), 409, "last_admin_protected");
        error(send(admin, "DELETE", ownerPath, null), 409, "last_admin_protected");
        friend(Map.of());
        error(send(admin, "POST", USERS, credentials("FRIEND", GUEST_PASSWORD)), 409, "username_exists");
        var list = result(send(admin, "GET", USERS, null), 200);
        assertEquals(4, list.getAsJsonObject("schema").getAsJsonArray("pages").size());
        assertEquals(5, list.getAsJsonObject("schema").getAsJsonArray("tasks").size());
        assertFalse(list.toString().contains("salt"));
        assertFalse(list.toString().contains("password"));
        error(send(guest, "GET", USERS, null), 403, "forbidden");
        assertEquals("/index.html", header(send(guest, "GET", "/accounts.html", null), "Location"));
        error(send(guest, "GET", "/v1/inventory", null), 403, "forbidden");
        String second = loginGuest();
        update(Map.of("note", "更新", "permissions", Map.of("pages", Map.of("storage", "view"))));
        assertEquals(200, send(guest, "GET", "/v1/inventory", null).statusCode());
        update(Map.of("enabled", false));
        for (var token : List.of(guest, second)) error(send(token, "GET", STATUS, null), 401, "auth_required");
        error(send(null, "POST", LOGIN, credentials("Friend", GUEST_PASSWORD)), 403, "account_disabled");
        update(Map.of("enabled", true));
        guest = loginGuest();
        result(send(admin, "POST", guestPath + "/revoke-sessions", null), 200);
        error(send(guest, "GET", STATUS, null), 401, "auth_required");
        guest = loginGuest();
        update(Map.of("password", "replacement", "admin", true));
        error(send(guest, "GET", STATUS, null), 401, "auth_required");
        error(send(null, "POST", LOGIN, credentials("friend", GUEST_PASSWORD)), 401, "invalid_credentials");
        guest = cookie(send(null, "POST", LOGIN, credentials("friend", "replacement")), 200);
        error(send(admin, "DELETE", ownerPath, null), 409, "self_delete");
        result(send(admin, "DELETE", guestPath, null), 200);
        error(send(guest, "GET", STATUS, null), 401, "auth_required");
        assertEquals(1, result(send(admin, "GET", USERS, null), 200).getAsJsonArray("users").size());
    }

    @Test void recoveryStatusProtectsPathsAndKeepsAuthenticationAvailable() throws Exception {
        start(true, true);
        error(send(null, "GET", STATUS, null), 401, "auth_required");
        assertEquals("/login.html", header(send(null, "GET", "/", null), "Location"));
        setup();
        friend(Map.of());
        assertTrue(result(send(admin, "GET", STATUS, null), 200).getAsJsonArray("configurationIssues").size() == 1);
        var status = result(send(guest, "GET", STATUS, null), 200);
        assertEquals("CONFIG_INVALID", status.get("state").getAsString());
        assertTrue(status.getAsJsonArray("configurationIssues").isEmpty());
        assertTrue(status.has("configurationNotice"));
        assertFalse(status.toString().contains("private error"));
        var user = status.getAsJsonObject("auth").getAsJsonObject("user");
        assertEquals(Set.of("id", "username", "admin", "permissions"), user.keySet());
        assertEquals("none", user.getAsJsonObject("permissions").getAsJsonObject("tasks").get("move").getAsString());
    }

    @Test void pageLevelsSeparateViewingFromEditing() throws Exception {
        start(true, false);
        setup();
        friend(Map.of("pages", Map.of("dashboard", "view", "backpack", "view", "coordinates", "view")));
        for (String path : List.of("task-anomalies", "task-runs", "coordinates", "player-inventory", "player-inventory/icons/stone")) {
            assertEquals(200, send(guest, "GET", "/v1/" + path, null).statusCode(), path);
        }
        for (String path : List.of("tasks", "task-folders", "task-diagnostics", "inventory", "warehouse-inventory")) {
            error(send(guest, "GET", "/v1/" + path, null), 403, "forbidden");
        }
        error(send(guest, "PUT", "/v1/player-inventory", "{}"), 403, "forbidden");
        String pointBody = "{\"name\":\"Friend point\",\"x\":4,\"y\":64,\"z\":5}";
        error(send(guest, "POST", "/v1/coordinates", pointBody), 403, "forbidden");
        update(Map.of("permissions", Map.of("pages", Map.of("backpack", "edit", "coordinates", "edit"))));
        result(send(guest, "POST", "/v1/coordinates", pointBody), 201);
        error(send(guest, "PUT", "/v1/player-inventory", "{}"), 400, "invalid_request");
        error(send(guest, "GET", "/v1/task-runs", null), 403, "forbidden");
    }

    @ParameterizedTest
    @CsvSource({"CLASSIFICATION,false", "CLASSIFICATION,true", "PICKUP,false", "PICKUP,true"})
    void editingPendingRoundsKeepsTheirOriginalSettings(String kind, boolean queued) throws Exception {
        start(true, false);
        setup();
        friend(Map.of("tasks", Map.of("auto_classify", "edit")));
        var zone = service.createCategoryZone(new CategoryZoneRequest("Storage",
                List.of(new CategoryBindingRequest(10, 64, 0, 10, 64, 0,
                        11, 64, 0, 11, 64, 0, "DIRECT_BLOCK_ID", List.of(), List.of()))))
                .categoryZones().getFirst();
        String path = "/v1/auto-classify-tasks";
        var body = V2Json.gson().toJsonTree(Map.of("kind", kind, "enabled", kind.equals("PICKUP"),
                "detection", Map.of("coordinateRef", "coordinate:" + point),
                "cacheLocationRef", "region:" + region, "classificationAreas",
                List.of(Map.of("categoryZoneRef", "category-zone:" + zone.id())))).getAsJsonObject();
        var created = result(send(guest, "POST", path, body.toString()), 201);
        UUID id = UUID.fromString(created.getAsJsonObject("item").get("id").getAsString());
        path += "/" + id;
        var blocker = queued ? runs.start(new TaskDefinition(UUID.randomUUID(), "当前任务",
                service.task(id).steps()), service.coordinates().coordinates()) : null;
        var run = service.runTask(id);
        assertEquals(queued ? TaskRunState.QUEUED : TaskRunState.RUNNING, run.state());

        body.add("revision", created.get("revision"));
        body.addProperty("cacheLocationRef", "coordinate:" + point);
        var saved = result(send(guest, "PUT", path, body.toString()), 200);
        assertEquals("coordinate:" + point, saved.getAsJsonObject("item").get("cacheLocationRef").getAsString());
        error(send(guest, "PUT", path, body.toString()), 409, "revision_conflict");
        error(send(guest, "DELETE", path, json(Map.of("revision", saved.get("revision")))),
                403, "running_task_protected");
        assertEquals(run.runId(), runs.pendingTask(id).orElseThrow().runId());
        if (queued) {
            runs.cancel(blocker.runId());
            runs.tick();
        }
        var original = runs.diagnostics().readRun(run.runId()).context();
        assertEquals("region:" + region, original.taskSettings().cacheLocationRef());
        assertEquals("region:" + region, original.task().steps().getFirst().parameters().get("cacheLocationRef"));
        runs.forceStop(run.runId());
        runs.tick();
        var next = service.runTask(id);
        assertEquals("coordinate:" + point, runs.diagnostics().readRun(next.runId()).context()
                .taskSettings().cacheLocationRef());
    }

    @Test void dedicatedTasksProtectEnabledListenersAndTheirGenericRoutes() throws Exception {
        start(true, false);
        setup();
        friend(Map.of("tasks", Map.of("auto_classify", "edit", "auto_eat", "edit")));
        String classifyPath = "/v1/auto-classify-tasks";
        var pickup = result(send(guest, "POST", classifyPath, json(Map.of(
                "kind", "PICKUP", "enabled", false, "detection", Map.of("coordinateRef", "coordinate:" + point),
                "cacheLocationRef", "region:" + region, "classificationAreas", List.of()))), 201);
        String pickupId = pickup.getAsJsonObject("item").get("id").getAsString();
        var started = result(send(guest, "POST", classifyPath + "/" + pickupId + "/start",
                json(Map.of("revision", pickup.get("revision")))), 200);
        var edited = result(send(guest, "PUT", classifyPath + "/" + pickupId, json(Map.of(
                "revision", started.get("revision"), "detection", Map.of("coordinateRef", "coordinate:" + point,
                        "intervalSeconds", 5), "cacheLocationRef", "region:" + region,
                "classificationAreas", List.of()))), 200);
        assertTrue(edited.getAsJsonObject("item").get("enabled").getAsBoolean());
        String eatPath = "/v1/auto-eat-tasks";
        var eat = result(send(guest, "POST", eatPath, json(Map.of("revision", edited.get("revision"),
                "foodItemId", "minecraft:bread", "intervalSeconds", 5, "foodLevelThreshold", 16))), 201);
        String eatId = eat.get("taskId").getAsString();
        result(send(guest, "POST", eatPath + "/" + eatId + "/start", json(Map.of("revision", eat.get("revision")))), 200);
        assertTrue(result(send(guest, "GET", TASKS, null), 200).toString().contains(eatId));
        for (String path : List.of(classifyPath + "/" + pickupId, eatPath + "/" + eatId,
                TASKS + "/" + pickupId, TASKS + "/" + eatId)) {
            error(send(guest, "DELETE", path, "{}"), 403, "running_task_protected");
        }
        update(Map.of("permissions", Map.of("tasks", Map.of("move", "edit"))));
        assertTrue(result(send(guest, "GET", TASKS, null), 200).getAsJsonArray("tasks").isEmpty());
        for (String id : List.of(pickupId, eatId)) error(send(guest, "POST", TASKS + "/" + id + "/runs", null), 403, "forbidden");
    }

    @Test void materialsAndRefreshResolveIndependentlyOnTheGenericEndpoint() throws Exception {
        start(true, false);
        setup();
        friend(Map.of("tasks", Map.of("refresh_cache", "view", "material_collection", "edit")));
        String target = "region:" + region;
        var refresh = result(send(admin, "POST", TASKS, json(Map.of("steps", List.of(Map.of(
                "moduleId", "REFRESH_CONTAINER_CACHE", "parameters", Map.of("targetRef", target)))))), 201);
        String refreshPath = TASKS + "/" + refresh.get("taskId").getAsString();
        String materials = json(Map.of("steps", List.of(Map.of("moduleId", "COLLECT_SCHEMATIC_MATERIALS",
                "parameters", Map.of("targetRef", target, "materials", json(Map.of("minecraft:glass", 3)))))));
        var created = result(send(guest, "POST", TASKS, materials), 201);
        String materialPath = TASKS + "/" + created.get("taskId").getAsString();
        assertEquals(2, created.getAsJsonArray("tasks").size());
        error(send(guest, "POST", refreshPath + "/start", "{}"), 403, "forbidden");
        result(send(guest, "POST", materialPath + "/runs", null), 202);
        error(send(guest, "POST", "/v1/schematic-materials", "invalid file"), 400, "invalid_request");
        update(Map.of("permissions", Map.of("tasks", Map.of("refresh_cache", "run"))));
        error(send(guest, "POST", "/v1/schematic-materials", "invalid file"), 403, "forbidden");
        var list = result(send(guest, "GET", TASKS, null), 200);
        assertEquals(1, list.getAsJsonArray("tasks").size());
        assertEquals(refresh.get("taskId"), list.getAsJsonArray("tasks").get(0).getAsJsonObject().get("id"));
        result(send(guest, "POST", refreshPath + "/start", json(Map.of("revision", list.get("revision")))), 200);
    }

    @Test void simultaneousSetupCreatesOnlyOneAdministrator() throws Exception {
        start(true, false);
        var ready = new java.util.concurrent.CyclicBarrier(2);
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<HttpResponse<String>> submit = () -> {
                ready.await();
                return send(null, "POST", SETUP, OWNER);
            };
            var first = workers.submit(submit);
            var second = workers.submit(submit);
            var responses = List.of(first.get(), second.get());
            var winner = responses.stream().filter(r -> r.statusCode() == 201).findFirst().orElseThrow();
            var loser = responses.stream().filter(r -> r.statusCode() == 403).findFirst().orElseThrow();
            error(loser, 403, "setup_completed");
            assertEquals(1, result(send(cookie(winner, 201), "GET", USERS, null), 200).getAsJsonArray("users").size());
        }
    }

    @Test void authorizedTasksAreFilteredAndSubmittedWithQueueAndDiagnosticsReadAccess() throws Exception {
        start(true, false);
        setup();
        friend(Map.of("tasks", Map.of("move", "edit")));
        String move = json(Map.of("steps", List.of(Map.of("moduleId", "MOVE_TO_COORDINATE",
                "parameters", Map.of("coordinateId", point.toString())))));
        String refresh = json(Map.of("steps", List.of(Map.of("moduleId", "REFRESH_CONTAINER_CACHE",
                "parameters", Map.of("targetRef", "region:" + region)))));
        String unknown = move.replace("]}", "," + JsonParser.parseString(move).getAsJsonObject()
                .getAsJsonArray("steps").get(0) + "]}");
        String other = result(send(admin, "POST", TASKS, refresh), 201).get("taskId").getAsString();
        String unknownId = result(send(admin, "POST", TASKS, unknown), 201).get("taskId").getAsString();
        var created = result(send(guest, "POST", TASKS, move), 201);
        assertEquals(1, created.getAsJsonArray("tasks").size());
        String task = TASKS + "/" + created.get("taskId").getAsString();
        error(send(guest, "POST", TASKS, unknown), 403, "forbidden");
        error(send(guest, "POST", TASKS, refresh), 403, "forbidden");
        var replacement = JsonParser.parseString(refresh).getAsJsonObject();
        replacement.add("revision", created.get("revision"));
        error(send(guest, "PUT", task, replacement.toString()), 403, "forbidden");
        for (String denied : List.of(other, unknownId)) {
            error(send(guest, "GET", TASKS + "/" + denied, null), 403, "forbidden");
            error(send(guest, "POST", TASKS + "/" + denied + "/runs", null), 403, "forbidden");
        }
        assertEquals(1, result(send(guest, "GET", TASKS, null), 200).getAsJsonArray("tasks").size());
        update(Map.of("permissions", Map.of("tasks", Map.of("move", "view"))));
        error(send(guest, "POST", task + "/runs", null), 403, "forbidden");
        update(Map.of("permissions", Map.of("tasks", Map.of("move", "run"))));
        error(send(guest, "POST", TASKS, move), 403, "forbidden");
        String runId = result(send(guest, "POST", task + "/runs", null), 202).get("runId").getAsString();
        var edit = JsonParser.parseString(move).getAsJsonObject();
        edit.add("revision", created.get("revision"));
        edit.addProperty("name", "New destination");
        error(send(guest, "PUT", task, edit.toString()), 403, "forbidden");
        error(send(guest, "GET", "/v1/task-diagnostics/archive", null), 403, "forbidden");
        for (String path : List.of("task-runs", "task-runs/" + runId, "task-diagnostics", "task-diagnostics/since/0",
                "task-diagnostics/run/" + runId, "task-modules", "task-folders", "task-triggers", "coordinates",
                "coordinate-resources", "regions", "category-zones", "category-rules", "category-zones/scan-diagnostics")) {
            var response = send(guest, "GET", "/v1/" + path, null);
            assertEquals(200, response.statusCode(), path + response.body());
        }
        for (String path : List.of("auto-classify-tasks", "auto-eat-tasks", "task-anomalies", "player-inventory")) {
            error(send(guest, "GET", "/v1/" + path, null), 403, "forbidden");
        }
        update(Map.of("permissions", Map.of("tasks", Map.of("move", "edit", "auto_classify", "edit", "auto_eat", "edit"),
                "pages", Map.of("coordinates", "edit", "dashboard", "view"))));
        for (String suffix : List.of("cancel", "force-stop", "retry-interruption", "skip-interruption")) {
            error(send(guest, "POST", "/v1/task-runs/" + runId + "/" + suffix, null), 403, "forbidden");
        }
        for (String path : List.of("task-runs", "task-anomalies", "task-anomalies/" + runId,
                "category-zones/scan-diagnostics", "category-zones/scan-diagnostics/" + runId)) {
            error(send(guest, "DELETE", "/v1/" + path, null), 403, "forbidden");
        }
        for (String path : List.of(task + "/stop", "/v1/auto-classify-tasks/" + runId + "/stop",
                "/v1/auto-eat-tasks/" + runId + "/stop", "/v1/task-folders", "/v1/task-triggers")) {
            error(send(guest, "POST", path, "{}"), 403, "forbidden");
        }
        result(send(guest, "PUT", task, edit.toString()), 200);
        error(send(guest, "DELETE", task, "{}"), 403, "running_task_protected");
        result(send(admin, "POST", "/v1/task-runs/" + runId + "/cancel", null), 200);
    }
}
