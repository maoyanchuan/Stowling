package dev.stowling.v2.api;

import dev.stowling.v2.control.SyncVersionTracker;
import dev.stowling.v2.model.TaskStorageExperiments;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.stowling.v2.config.StartupConfiguration.Issue;
import dev.stowling.v2.config.V2RevisionConflictException;
import dev.stowling.v2.config.V2ValidationException;
import dev.stowling.v2.control.AutoClassifyDetectionRequest;
import dev.stowling.v2.control.AutoClassifyAreaRequest;
import dev.stowling.v2.control.AutoClassifyTaskRequest;
import dev.stowling.v2.control.AutoClassifyTaskUpdateRequest;
import dev.stowling.v2.control.AutoEatTask;
import dev.stowling.v2.control.CoordinateInUseException;
import dev.stowling.v2.control.CategoryBindingRequest;
import dev.stowling.v2.control.CategoryContainerOverrideRequest;
import dev.stowling.v2.control.CategoryZoneExpansionRequest;
import dev.stowling.v2.control.CategoryZoneRequest;
import dev.stowling.v2.control.CategoryZoneUpdateRequest;
import dev.stowling.v2.control.CoordinateRequest;
import dev.stowling.v2.control.CoordinateUpdateRequest;
import dev.stowling.v2.control.RevisionRequest;
import dev.stowling.v2.control.RegionRequest;
import dev.stowling.v2.control.RegionUpdateRequest;
import dev.stowling.v2.control.TaskRequest;
import dev.stowling.v2.control.TaskStepRequest;
import dev.stowling.v2.control.TaskInUseException;
import dev.stowling.v2.control.TaskFolderRequest;
import dev.stowling.v2.control.TaskFolderUpdateRequest;
import dev.stowling.v2.control.TaskTriggerRequest;
import dev.stowling.v2.control.TaskTriggerUpdateRequest;
import dev.stowling.v2.control.TaskUpdateRequest;
import dev.stowling.v2.control.V2ControlService;
import dev.stowling.v2.control.V2NotFoundException;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.model.TaskInterruptionMode;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskStepKind;
import dev.stowling.v2.model.TaskTriggerType;
import dev.stowling.v2.runtime.TaskRunNotFoundException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

public final class V2ControlServer implements AutoCloseable {
    private static final int MAX_REQUEST_BYTES = 64 * 1024;
    private static final String JSON_TYPE = "application/json; charset=utf-8";
    private static final String INVENTORY_ICON_PATH = "/v1/player-inventory/icons/";

    private final InetSocketAddress address;
    private final V2ControlService service;
    private final WebAuthStore auth;
    private final SyncVersionTracker sync;
    private final Runnable checkConfig;
    private final Duration syncHeartbeat;
    private final WebAuthHttp authHttp;
    private static final Map<String, String> AUTH_FILES = Map.of(
            "/login.html", "text/html; charset=utf-8", "/accounts.html", "text/html; charset=utf-8",
            "/login.js", "application/javascript; charset=utf-8", "/accounts.js", "application/javascript; charset=utf-8",
            "/auth.css", "text/css; charset=utf-8");
    private final List<Issue> configurationIssues;
    private final UUID staticResourceSession = UUID.randomUUID();
    private static final String VIEW = "X-Stowling-View";
    private final Map<String, StaticContent> staticContent;
    private HttpServer server;
    private ExecutorService executor;
    private SyncEventHub events;
    private Supplier<AreaBounds> litematicaSelection;

    public void setLitematicaSelection(Supplier<AreaBounds> reader) {
        litematicaSelection = Objects.requireNonNull(reader);
    }

    public V2ControlServer(InetSocketAddress address, V2ControlService service) {
        this(address, Objects.requireNonNull(service, "service"), List.of(), WebAuthStore.disabled());
    }

    private V2ControlServer(
            InetSocketAddress address,
            V2ControlService service,
            List<Issue> configurationIssues,
            WebAuthStore auth
    ) {
        this(address, service, configurationIssues, auth, Duration.ofSeconds(15));
    }

    V2ControlServer(InetSocketAddress address, V2ControlService service, List<Issue> configurationIssues,
            WebAuthStore auth, Duration syncHeartbeat) {
        this.address = Objects.requireNonNull(address, "address");
        this.syncHeartbeat = syncHeartbeat;
        this.service = service;
        this.auth = Objects.requireNonNull(auth);
        this.authHttp = new WebAuthHttp(auth);
        this.configurationIssues = List.copyOf(configurationIssues);
        if (service == null) {
            sync = new SyncVersionTracker();
            sync.changed(SyncVersionTracker.Domain.RUNTIME); // CONFIG_INVALID
            var configs = new dev.stowling.v2.config.ConfigStore(
                    java.nio.file.Path.of(configurationIssues.getFirst().file()));
            configs.trackChanges(sync);
            checkConfig = configs::checkExternalChanges;
        } else {
            sync = service.syncVersions();
            checkConfig = service::checkExternalConfig;
        }
        var files = new LinkedHashMap<>(loadStaticContent());
        if (auth.enabled) {
            sync.changed(SyncVersionTracker.Domain.AUTH);
            auth.onChange(() -> sync.changed(SyncVersionTracker.Domain.AUTH));
            AUTH_FILES.forEach((path, type) -> {
                var file = read("stowling-web" + path, type, false);
                if (file != null) files.put(path, file);
            });
        }
        files.replaceAll((path, file) -> file.contentType().startsWith("text/html")
                ? versionedPage(file, files) : file);
        this.staticContent = Map.copyOf(files);
    }

    public static V2ControlServer loopback(V2ControlService service, int port) {
        return new V2ControlServer(loopback(port), service);
    }

    public static V2ControlServer loopback(V2ControlService service, int port, WebAuthStore auth) {
        return new V2ControlServer(loopback(port), Objects.requireNonNull(service), List.of(), auth);
    }

    public static V2ControlServer recovery(List<Issue> issues, int port) {
        return recovery(issues, port, WebAuthStore.disabled());
    }

    public static V2ControlServer recovery(List<Issue> issues, int port, WebAuthStore auth) {
        if (issues.isEmpty()) {
            throw new IllegalArgumentException("recovery requires configuration issues");
        }
        return new V2ControlServer(loopback(port), null, issues, auth);
    }

    public synchronized void start() throws IOException {
        if (server != null) {
            throw new IllegalStateException("server already started");
        }
        HttpServer created = HttpServer.create(address, 0);
        ExecutorService createdExecutor = Executors.newFixedThreadPool(
                4,
                new ControlThreadFactory()
        );
        var createdEvents = new SyncEventHub(sync, checkConfig, syncHeartbeat);
        created.createContext("/", exchange -> handle(exchange, createdEvents));
        created.setExecutor(createdExecutor);
        created.start();
        server = created;
        executor = createdExecutor;
        events = createdEvents;
    }

    public synchronized InetSocketAddress localAddress() {
        if (server == null) {
            throw new IllegalStateException("server is not running");
        }
        return server.getAddress();
    }

    public synchronized void stop() {
        HttpServer active = server;
        ExecutorService activeExecutor = executor;
        server = null;
        executor = null;
        if (active != null) {
            // Close the sockets first so even a stalled stream write can return.
            active.stop(0);
            events.close();
            events = null;
        }
        if (activeExecutor != null) {
            activeExecutor.shutdownNow();
            try {
                activeExecutor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void close() {
        stop();
    }

    private void handle(HttpExchange exchange, SyncEventHub hub) {
        boolean handOff = false;
        try {
            applySecurityHeaders(exchange);
            String path = exchange.getRequestURI().getRawPath();
            String method = exchange.getRequestMethod();
            String token = auth.enabled ? WebAuthHttp.token(exchange) : null;
            var user = auth.enabled ? auth.user(token) : null;
            if (!authHttp.gate(exchange, path, method, user)) return;
            WebAccess access = accessFor(user);
            if (access != null && !access.pageAllowed(path)) throw WebAccess.forbidden();
            StaticContent content = staticContent.get(path);
            if (content != null) {
                serveStatic(exchange, content);
                return;
            }
            String query = exchange.getRequestURI().getRawQuery();
            boolean warehouseQuery = path.equals("/v1/warehouse-inventory") && method.equals("GET")
                    && ("force=true".equals(query) || "force=false".equals(query));
            boolean scopedSync = "/v1/sync-events".equals(path) && "GET".equals(method)
                    && query != null && !WebViews.domains(query).isEmpty();
            if (query != null && !warehouseQuery && !scopedSync
                    || path.contains("%")
                    || path.contains("\\")) {
                throw new RequestFailure(400, "invalid_request", "Invalid request target");
            }
            if (configurationIssues.isEmpty() && "/v1/schematic-materials".equals(path)) {
                if (access != null) access.authorize(method, path);
                previewSchematic(exchange);
                return;
            }
            String body = readBody(exchange.getRequestBody(), path.equals("/v1/category-zones")
                    || path.startsWith("/v1/category-zones/") ? 2 * 1024 * 1024 : MAX_REQUEST_BYTES);
            if (authHttp.handles(path)) {
                authHttp.handle(exchange, path, method, body, token);
                return;
            }
            if (auth.enabled && (!method.equals("GET") && !method.equals("HEAD") || path.equals("/v1/sync-events"))) {
                // The session or grants can change while the client is uploading the request.
                user = auth.user(token);
                if (user == null) {
                    authHttp.requireLogin(exchange);
                    return;
                }
                access = accessFor(user);
            }
            if (access != null) access.authorize(method, path);
            if ("/v1/sync-events".equals(path)) {
                requireMethod(method, "GET");
                requireEmpty(body);
                var domains = scopedSync ? WebViews.domains(query) : Set.<String>of();
                hub.open(exchange, () -> scopedSnapshot(sessionSnapshot(token), domains));
                handOff = true;
            } else if ("/v1/sync-versions".equals(path)) {
                requireMethod(method, "GET");
                requireEmpty(body);
                checkConfig.run();
                String view = exchange.getRequestHeaders().getFirst(VIEW);
                sendJson(exchange, 200, scopedSnapshot(visibleSnapshot(access), WebViews.domains("page=" + view)));
            } else if ("/v1/status".equals(path)) {
                requireMethod(method, "GET");
                requireEmpty(body);
                JsonObject status;
                if (configurationIssues.isEmpty()) {
                    status = V2Json.gson().toJsonTree(service.status()).getAsJsonObject();
                } else {
                    status = V2Json.gson().toJsonTree(Map.of("state", "CONFIG_INVALID", "observedAt", Instant.now(),
                            "configurationIssues", access == null ? configurationIssues : List.of())).getAsJsonObject();
                    if (access != null) status.addProperty("configurationNotice", "配置需要管理员修复，请联系管理员");
                }
                if (auth.enabled) status.add("auth", V2Json.gson().toJsonTree(Map.of("enabled", true, "user", user)));
                exchange.getResponseHeaders().set("X-Stowling-Web", staticResourceSession.toString());
                sendJson(exchange, 200, status);
            } else if (configurationIssues.isEmpty()) {
                dispatch(exchange, path, method, body, access);
            } else {
                sendError(exchange, 503, "configuration_invalid",
                        "请修正配置文件并重启 Minecraft");
            }
        } catch (RequestFailure exception) {
            if (exception.allow != null) {
                exchange.getResponseHeaders().set("Allow", exception.allow);
            }
            sendErrorQuietly(
                    exchange,
                    exception.status,
                    exception.code,
                    exception.getMessage()
            );
        } catch (V2RevisionConflictException exception) {
            sendErrorQuietly(exchange, 409, "revision_conflict", exception.getMessage());
        } catch (TaskRunNotFoundException exception) {
            sendErrorQuietly(exchange, 404, "not_found", exception.getMessage());
        } catch (CoordinateInUseException exception) {
            sendJsonQuietly(exchange, 409, new ErrorResponse(new ErrorBody(
                    "coordinate_in_use",
                    exception.getMessage(),
                    exception.taskNames()
            )));
        } catch (TaskInUseException exception) {
            sendJsonQuietly(exchange, 409, new ErrorResponse(new ErrorBody(
                    "task_in_use",
                    exception.getMessage(),
                    exception.taskNames()
            )));
        } catch (V2NotFoundException exception) {
            sendErrorQuietly(exchange, 404, "not_found", exception.getMessage());
        } catch (IllegalStateException exception) {
            sendErrorQuietly(
                    exchange,
                    409,
                    "invalid_state",
                    exception.getMessage()
            );
        } catch (IllegalArgumentException exception) {
            sendErrorQuietly(exchange, 400, "invalid_request", exception.getMessage());
        } catch (Exception exception) {
            sendErrorQuietly(
                    exchange,
                    500,
                    "internal_error",
                    "The request could not be completed"
            );
        } finally {
            if (!handOff) exchange.close();
        }
    }

    private static SyncVersionTracker.Snapshot scopedSnapshot(SyncVersionTracker.Snapshot snapshot, Set<String> domains) {
        if (snapshot == null || domains.isEmpty()) return snapshot;
        var versions = new LinkedHashMap<>(snapshot.versions());
        versions.keySet().retainAll(domains);
        return new SyncVersionTracker.Snapshot(snapshot.active() && domains.contains("runtime"), versions);
    }

    private SyncVersionTracker.Snapshot sessionSnapshot(String token) {
        if (!auth.enabled) return visibleSnapshot(null);
        // Pair the grants with their auth version before releasing the store lock.
        synchronized (auth) {
            var user = auth.user(token);
            return user == null ? null : visibleSnapshot(accessFor(user));
        }
    }

    private SyncVersionTracker.Snapshot visibleSnapshot(WebAccess access) {
        var snapshot = sync.snapshot();
        if (access != null) snapshot.versions().keySet().removeIf(domain -> !access.canSeeVersion(domain));
        return snapshot;
    }

    private WebAccess accessFor(WebAuthStore.User user) {
        return user != null && !user.admin() ? new WebAccess(user.permissions(), service) : null;
    }

    private void dispatch(
            HttpExchange exchange,
            String path,
            String method,
            String body,
            WebAccess access
    ) throws IOException {
        if (path.startsWith(INVENTORY_ICON_PATH)) {
            requireMethod(method, "GET");
            requireEmpty(body);
            String model = path.substring(INVENTORY_ICON_PATH.length());
            sendJson(exchange, 200, service.playerItemIcon(model));
            return;
        }
        if ("/v1/player-inventory".equals(path)) {
            if ("GET".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, service.playerInventory());
            } else if ("PUT".equals(method)) {
                JsonObject json = object(body);
                requireFields(json, Set.of("revision", "slotIndex", "locked"));
                sendJson(exchange, 200, service.setPlayerInventoryLocked(
                        string(json, "revision"), integer(json, "slotIndex"), requiredBoolean(json, "locked")));
            } else {
                throw methodNotAllowed("GET, PUT");
            }
            return;
        }
        if (path.startsWith("/v1/material-history/")) {
            requireMethod(method, "GET");
            requireEmpty(body);
            var id = uuid(path.substring("/v1/material-history/".length()));
            if (access != null) access.authorizeTask("GET", "/v1/tasks/" + id);
            if (!dev.stowling.v2.model.MaterialRequirements.isCollectionTask(service.task(id).steps())) {
                throw invalid("请选择自动收集材料任务");
            }
            sendJson(exchange, 200, service.materialHistory(id));
            return;
        }
        if ("/v1/auto-eat-foods".equals(path)) {
            requireMethod(method, "GET");
            requireEmpty(body);
            sendJson(exchange, 200, dev.stowling.client.automation.AutoEatFoodCatalog.entries());
            return;
        }
        if ("/v1/material-catalog".equals(path)) {
            requireMethod(method, "GET");
            requireEmpty(body);
            sendJson(exchange, 200, dev.stowling.client.automation.MaterialCatalog.entries());
            return;
        }
        if ("/v1/warehouse-inventory".equals(path)) {
            requireMethod(method, "GET");
            requireEmpty(body);
            var snapshot = service.warehouseInventory("force=true".equals(exchange.getRequestURI().getRawQuery()));
            sendJson(exchange, 200, WebViews.inventory(snapshot, exchange.getRequestHeaders().getFirst(VIEW)));
            return;
        }
        if ("/v1/inventory".equals(path)) {
            requireMethod(method, "GET");
            requireEmpty(body);
            sendJson(exchange, 200, service.inventory());
            return;
        }
        if ("/v1/task-modules".equals(path)) {
            requireMethod(method, "GET");
            requireEmpty(body);
            sendJson(exchange, 200, service.modules());
            return;
        }
        if ("/v1/category-rules".equals(path)) {
            requireMethod(method, "GET");
            requireEmpty(body);
            sendJson(exchange, 200, service.categoryRules());
            return;
        }
        if (path.equals("/v1/task-diagnostics/archive")) {
            requireMethod(method, "GET");
            requireEmpty(body);
            if (access != null) throw WebAccess.forbidden();
            var report = service.diagnosticDownload();
            var headers = exchange.getResponseHeaders();
            headers.set("Content-Type", "application/zip");
            headers.set("Cache-Control", "no-store");
            headers.set("X-Stowling-Version", report.version().replaceAll("[^a-zA-Z0-9._-]", "_"));
            exchange.sendResponseHeaders(200, report.bytes().length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(report.bytes());
            }
            return;
        }
        if (path.startsWith("/v1/task-diagnostics/run/")) {
            requireMethod(method, "GET");
            requireEmpty(body);
            UUID runId = uuid(path.substring("/v1/task-diagnostics/run/".length()));
            sendJson(exchange, 200, service.taskDiagnostics(runId));
            return;
        }
        if ("/v1/task-diagnostics".equals(path)
                || path.startsWith("/v1/task-diagnostics/since/")) {
            requireMethod(method, "GET");
            requireEmpty(body);
            long after = 0;
            int limit = dev.stowling.v2.runtime.TaskDiagnosticLog.CAPACITY;
            if (!"/v1/task-diagnostics".equals(path)) {
                String cursor = path.substring("/v1/task-diagnostics/since/".length());
                if (!cursor.matches("[0-9]{1,18}")) {
                    throw new RequestFailure(400, "invalid_request", "Invalid diagnostic cursor");
                }
                after = Long.parseLong(cursor);
                limit = 1000;
            }
            sendJson(exchange, 200, service.taskDiagnostics(after, limit));
            return;
        }
        if ("/v1/task-runs".equals(path)) {
            if ("GET".equals(method)) {
                requireEmpty(body);
                var runs = service.taskRuns();
                sendJson(exchange, 200, "dashboard".equals(exchange.getRequestHeaders().getFirst(VIEW))
                        ? WebViews.overview(runs) : runs);
            } else if ("DELETE".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, service.clearTaskRunHistory());
            } else {
                throw methodNotAllowed("GET, DELETE");
            }
            return;
        }
        if ("/v1/task-anomalies".equals(path)) {
            if ("GET".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, service.taskAnomalies());
            } else if ("DELETE".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, service.clearAllTaskAnomalies());
            } else {
                throw methodNotAllowed("GET, DELETE");
            }
            return;
        }
        if (path.startsWith("/v1/task-anomalies/")) {
            requireMethod(method, "DELETE");
            requireEmpty(body);
            UUID id = pathUuid(path, "/v1/task-anomalies/");
            sendJson(exchange, 200, service.clearTaskAnomaly(id));
            return;
        }
        if ("/v1/task-triggers".equals(path)) {
            if ("GET".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, service.taskTriggers());
            } else if ("POST".equals(method)) {
                sendJson(
                        exchange,
                        201,
                        service.createTaskTrigger(
                                taskTriggerRequest(object(body), false)
                        )
                );
            } else {
                throw methodNotAllowed("GET, POST");
            }
            return;
        }
        if ("/v1/task-folders".equals(path)) {
            if ("GET".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, service.taskFolders());
            } else if ("POST".equals(method)) {
                JsonObject json = object(body);
                requireFields(json, Set.of("name"));
                sendJson(
                        exchange,
                        201,
                        service.createTaskFolder(new TaskFolderRequest(
                                string(json, "name")
                        ))
                );
            } else {
                throw methodNotAllowed("GET, POST");
            }
            return;
        }
        if ("/v1/coordinates/litematica".equals(path)) {
            requireMethod(method, "GET");
            requireEmpty(body);
            if (litematicaSelection == null) throw new IllegalStateException("未安装投影模组。");
            sendJson(exchange, 200, litematicaSelection.get());
            return;
        }
        if ("/v1/coordinate-resources".equals(path)) {
            if ("GET".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, WebViews.directory(service.coordinateDirectory(),
                        exchange.getRequestHeaders().getFirst(VIEW), litematicaSelection != null));
            } else {
                requireMethod(method, "PUT");
                JsonObject json = object(body);
                requireFieldsAny(json, Set.of("revision", "resourceRef", "folderId", "beforeRef"),
                        Set.of("revision", "resourceRef"));
                sendJson(exchange, 200, service.placeCoordinateBookmark(string(json, "revision"),
                        string(json, "resourceRef"), optionalUuid(json, "folderId"),
                        optionalString(json, "beforeRef")));
            }
            return;
        }
        if (coordinateCatalogRoute(exchange, method, path, body, "/v1/coordinate-folders", true)
                || coordinateCatalogRoute(exchange, method, path, body, "/v1/warehouses", false)) {
            return;
        }
        if ("/v1/coordinates".equals(path)) {
            if ("GET".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, service.coordinates());
            } else if ("POST".equals(method)) {
                JsonObject json = object(body);
                requireFieldsAny(
                        json,
                        Set.of("name", "x", "y", "z", "dimension", "radius"),
                        Set.of("name", "x", "y", "z")
                );
                sendJson(exchange, 201, service.createCoordinate(new CoordinateRequest(
                        string(json, "name"),
                        integer(json, "x"),
                        integer(json, "y"),
                        integer(json, "z"),
                        optionalString(json, "dimension"),
                        optionalInteger(json, "radius")
                )));
            } else {
                throw methodNotAllowed("GET, POST");
            }
            return;
        }
        if (path.matches("/v1/(tasks|auto-classify-tasks|auto-eat-tasks)(/.*)?")) {
            TaskReply reply;
            if (access == null) {
                reply = taskRoute(path, method, body, access);
            } else {
                synchronized (service) {
                    reply = authorizedTaskRoute(path, method, body, access);
                    if (reply.value instanceof dev.stowling.v2.control.TaskListResponse list) {
                        reply = new TaskReply(reply.status, access.visible(list));
                    }
                }
            }
            sendJson(exchange, reply.status, reply.value);
            return;
        }
        if ("/v1/regions".equals(path)) {
            if ("GET".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, service.regions());
            } else if ("POST".equals(method)) {
                JsonObject json = object(body);
                requireFieldsAny(json,
                        Set.of("name", "firstX", "firstY", "firstZ", "secondX", "secondY", "secondZ",
                                "storageEnabled", "storageMode"),
                        Set.of("name", "firstX", "firstY", "firstZ", "secondX", "secondY", "secondZ"));
                sendJson(exchange, 201, service.createRegion(regionRequest(json), regionStorageEnabled(json)));
            } else {
                throw methodNotAllowed("GET, POST");
            }
            return;
        }
        if ("/v1/category-zones/scan-diagnostics".equals(path)) {
            if ("GET".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, service.categoryScanDiagnostics());
            } else if ("DELETE".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, service.clearCategoryScanDiagnostics());
            } else {
                throw methodNotAllowed("GET, DELETE");
            }
            return;
        }
        if (path.startsWith("/v1/category-zones/scan-diagnostics/")) {
            requireMethod(method, "GET");
            requireEmpty(body);
            UUID id = pathUuid(path, "/v1/category-zones/scan-diagnostics/");
            sendJson(exchange, 200, service.categoryScanDiagnostic(id));
            return;
        }
        if ("/v1/category-zones/scan".equals(path)) {
            requireMethod(method, "POST");
            JsonObject json = object(body);
            requireFieldsAny(json, Set.of("area", "scan", "categoryOptions", "refreshMarkers",
                    "previousScan", "supportBlockAssignments", "supportBlockIds", "supportSelectionOnly",
                    "autoStandingEnabled", "boxPlacementEnabled"), Set.of("area"));
            dev.stowling.v2.config.CategoryScanJson.area(json.get("area"));
            var result = service.scanCategoryZone(new dev.stowling.v2.control.CategoryScanRequest(
                    V2Json.gson().fromJson(json.get("area"), dev.stowling.v2.model.AreaBounds.class),
                    categoryScan(json, "scan"), categoryOptions(json), optionalBoolean(json, "refreshMarkers"),
                    categoryScan(json, "previousScan"), dev.stowling.v2.config.SupportBlockJson.read(json),
                    stringArray(json, "supportBlockIds"), optionalBoolean(json, "supportSelectionOnly"),
                    optionalBooleanValue(json, "autoStandingEnabled"),
                    optionalBooleanValue(json, "boxPlacementEnabled")));
            sendJson(exchange, 200, WebViews.editorScan(result));
            return;
        }
        if ("/v1/category-zones".equals(path)) {
            if ("GET".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, service.categoryZones());
            } else if ("POST".equals(method)) {
                JsonObject json = object(body);
                requireFieldsAny(
                        json,
                        Set.of("name", "bindings", "expansion", "categoryOptions", "overallArea",
                                "scan", "supportBlockAssignments"),
                        Set.of("name", "bindings")
                );
                sendJson(
                        exchange,
                        201,
                        WebViews.savedZones(service.createCategoryZone(categoryZoneRequest(json)))
                );
            } else {
                throw methodNotAllowed("GET, POST");
            }
            return;
        }
        if (path.startsWith("/v1/category-zones/")) {
            UUID id = pathUuid(path, "/v1/category-zones/");
            if ("GET".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, service.categoryZone(id));
            } else if ("PUT".equals(method)) {
                JsonObject json = object(body);
                requireFieldsAny(
                        json,
                        Set.of("revision", "name", "bindings", "expansion", "categoryOptions",
                                "overallArea", "scan", "reverifyScanOnSave", "supportBlockAssignments"),
                        Set.of("revision", "name", "bindings")
                );
                dev.stowling.v2.config.CategoryStandingMigration.migrate(json);
                var scan = categoryScan(json, "scan");
                preserveCategorySettings(json, service.categoryZone(id), scan);
                var updated = service.updateCategoryZone(
                        id,
                        new CategoryZoneUpdateRequest(
                                string(json, "revision"),
                                string(json, "name"),
                                categoryBindings(json),
                                categoryExpansion(json),
                                categoryOptions(json),
                                areaBounds(json, "overallArea"),
                                scan, optionalBoolean(json, "reverifyScanOnSave"),
                                dev.stowling.v2.config.SupportBlockJson.read(json)
                        )
                );
                sendJson(exchange, 200, WebViews.savedZones(updated));
            } else if ("DELETE".equals(method)) {
                sendJson(exchange, 200, service.deleteCategoryZone(
                        id,
                        revision(body)
                ));
            } else {
                throw methodNotAllowed("GET, PUT, DELETE");
            }
            return;
        }
        if (path.startsWith("/v1/regions/")) {
            UUID id = pathUuid(path, "/v1/regions/");
            if ("GET".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, service.region(id));
            } else if ("PUT".equals(method)) {
                JsonObject json = object(body);
                requireFieldsAny(json,
                        Set.of("revision", "name", "firstX", "firstY", "firstZ",
                                "secondX", "secondY", "secondZ", "storageEnabled", "storageMode"),
                        Set.of("revision", "name", "firstX", "firstY", "firstZ", "secondX", "secondY", "secondZ"));
                sendJson(exchange, 200, service.updateRegion(
                        id,
                        new RegionUpdateRequest(
                                string(json, "revision"),
                                string(json, "name"),
                                integer(json, "firstX"),
                                integer(json, "firstY"),
                                integer(json, "firstZ"),
                                integer(json, "secondX"),
                                integer(json, "secondY"),
                                integer(json, "secondZ"),
                                regionStorageMode(json)
                        ),
                        regionStorageEnabled(json)
                ));
            } else if ("DELETE".equals(method)) {
                sendJson(exchange, 200, service.deleteRegion(
                        id,
                        revision(body)
                ));
            } else {
                throw methodNotAllowed("GET, PUT, DELETE");
            }
            return;
        }
        if (path.startsWith("/v1/coordinates/")) {
            UUID id = pathUuid(path, "/v1/coordinates/");
            if ("GET".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, service.coordinate(id));
            } else if ("PUT".equals(method)) {
                JsonObject json = object(body);
                requireFieldsAny(
                        json,
                        Set.of(
                                "revision",
                                "name",
                                "x",
                                "y",
                                "z",
                                "dimension",
                                "radius"
                        ),
                        Set.of("revision", "name", "x", "y", "z")
                );
                sendJson(exchange, 200, service.updateCoordinate(id,
                        new CoordinateUpdateRequest(
                                string(json, "revision"),
                                string(json, "name"),
                                integer(json, "x"),
                                integer(json, "y"),
                                integer(json, "z"),
                                optionalString(json, "dimension"),
                                optionalInteger(json, "radius")
                        )));
            } else if ("DELETE".equals(method)) {
                sendJson(exchange, 200, service.deleteCoordinate(
                        id,
                        revision(body)
                ));
            } else {
                throw methodNotAllowed("GET, PUT, DELETE");
            }
            return;
        }
        if (method.equals("GET") && path.matches("/v1/task-runs/[^/]+")) {
            requireEmpty(body);
            UUID id = pathUuid(path, "/v1/task-runs/");
            var list = service.taskRuns();
            var run = java.util.stream.Stream.concat(list.runs().stream(), list.queue().stream())
                    .filter(item -> item.runId().equals(id)).findFirst()
                    .orElseThrow(() -> new V2NotFoundException("运行记录不存在"));
            sendJson(exchange, 200, run);
            return;
        }
        if (path.startsWith("/v1/task-runs/") && path.endsWith("/cancel")) {
            requireMethod(method, "POST");
            requireEmpty(body);
            String value = path.substring(
                    "/v1/task-runs/".length(),
                    path.length() - "/cancel".length()
            );
            service.cancelRun(uuid(value));
            sendJson(exchange, 200, Map.of("cancelled", true));
            return;
        }
        String runPrefix = "/v1/task-runs/";
        String forceStopSuffix = "/force-stop";
        if (path.startsWith(runPrefix) && path.substring(runPrefix.length())
                .endsWith(forceStopSuffix)) {
            requireMethod(method, "POST");
            requireEmpty(body);
            String runPath = path.substring(0, path.length() - forceStopSuffix.length());
            service.forceStopRun(pathUuid(runPath, runPrefix));
            sendJson(exchange, 202, Map.of("accepted", true));
            return;
        }
        if (path.startsWith("/v1/task-runs/")
                && path.endsWith("/retry-interruption")) {
            requireMethod(method, "POST");
            String prefix = "/v1/task-runs/";
            String suffix = "/retry-interruption";
            String value = path.substring(
                    prefix.length(),
                    path.length() - suffix.length()
            );
            if (body.isBlank()) {
                service.retryInterruption(uuid(value));
            } else {
                var request = object(body);
                requireFieldsAny(request, Set.of("restoredStorage"), Set.of("restoredStorage"));
                var items = jsonObject(request.get("restoredStorage"), "restoredStorage");
                Map<String, Integer> restored = new java.util.LinkedHashMap<>();
                for (String item : items.keySet()) {
                    int count = integer(items, item);
                    if (count <= 0) throw invalid("核对数量必须为正整数");
                    restored.put(item, count);
                }
                service.retryInterruption(uuid(value), restored);
            }
            sendJson(exchange, 200, Map.of("retried", true));
            return;
        }
        if (path.startsWith("/v1/task-runs/")
                && path.endsWith("/skip-interruption")) {
            requireMethod(method, "POST");
            requireEmpty(body);
            String prefix = "/v1/task-runs/";
            String suffix = "/skip-interruption";
            String value = path.substring(
                    prefix.length(),
                    path.length() - suffix.length()
            );
            service.skipInterruption(uuid(value));
            sendJson(exchange, 200, Map.of("skipped", true));
            return;
        }
        if (path.startsWith("/v1/task-triggers/")) {
            UUID id = pathUuid(path, "/v1/task-triggers/");
            if ("GET".equals(method)) {
                requireEmpty(body);
                sendJson(exchange, 200, service.taskTrigger(id));
            } else if ("PUT".equals(method)) {
                JsonObject json = object(body);
                TaskTriggerRequest request = taskTriggerRequest(json, true);
                sendJson(exchange, 200, service.updateTaskTrigger(
                        id,
                        new TaskTriggerUpdateRequest(
                                string(json, "revision"),
                                request.name(),
                                request.type(),
                                request.targetTaskId(),
                                request.priority(),
                                request.intervalTicks(),
                                request.cooldownTicks(),
                                request.coordinateId(),
                                request.itemFilter(),
                                request.foodLevelThreshold(),
                                request.cacheRegionId()
                        )
                ));
            } else if ("DELETE".equals(method)) {
                sendJson(exchange, 200, service.deleteTaskTrigger(
                        id,
                        revision(body)
                ));
            } else {
                throw methodNotAllowed("GET, PUT, DELETE");
            }
            return;
        }
        if (path.startsWith("/v1/task-folders/")) {
            UUID id = pathUuid(path, "/v1/task-folders/");
            if ("PUT".equals(method)) {
                JsonObject json = object(body);
                requireFields(json, Set.of("revision", "name"));
                sendJson(exchange, 200, service.updateTaskFolder(
                        id,
                        new TaskFolderUpdateRequest(
                                string(json, "revision"),
                                string(json, "name")
                        )
                ));
            } else if ("DELETE".equals(method)) {
                sendJson(exchange, 200, service.deleteTaskFolder(
                        id,
                        revision(body)
                ));
            } else {
                throw methodNotAllowed("PUT, DELETE");
            }
            return;
        }
        throw new RequestFailure(404, "not_found", "Route not found");
    }

    private TaskReply authorizedTaskRoute(String path, String method, String body, WebAccess access) {
        access.authorizeTask(method, path);
        return taskRoute(path, method, body, access);
    }

    private record TaskReply(int status, Object value) {}

    private TaskReply taskRoute(String path, String method, String body, WebAccess access) {
        if ("/v1/tasks".equals(path)) {
            if ("GET".equals(method)) {
                requireEmpty(body);
                return new TaskReply(200, service.tasks());
            } else if ("POST".equals(method)) {
                JsonObject json = object(body);
                requireFieldsAny(
                        json,
                        Set.of(
                                "name",
                                "priority",
                                "repeatWhenIdle",
                                "steps",
                                "interruptionMode",
                                "interruptionTaskRef",
                                "defaultInterruptionFlow",
                                "requeueAfterInterruption",
                                "folderId",
                                "cleanupPolicy",
                                "schedule"
                        ),
                        Set.of("steps")
                );
                var request = taskRequest(json);
                if (access != null) access.authorizeDefinition(request.steps(), request.interruptionTaskRef());
                return new TaskReply(201, service.createTask(request));
            } else {
                throw methodNotAllowed("GET, POST");
            }
        }
        if ("/v1/auto-eat-tasks".equals(path)) {
            if ("GET".equals(method)) {
                requireEmpty(body);
                return new TaskReply(200, service.autoEatTasks());
            } else if ("POST".equals(method)) {
                JsonObject json = object(body);
                return new TaskReply(201, service.saveAutoEatTask(null, string(json, "revision"),
                        autoEatSettings(json)));
            } else {
                throw methodNotAllowed("GET, POST");
            }
        }
        if (path.startsWith("/v1/auto-eat-tasks/")) {
            String suffix = path.substring("/v1/auto-eat-tasks/".length());
            if (suffix.endsWith("/start") || suffix.endsWith("/stop")) {
                requireMethod(method, "POST");
                UUID id = uuid(suffix.substring(0, suffix.lastIndexOf('/')));
                return new TaskReply(200, service.setAutoEatListening(
                        id, revision(body), suffix.endsWith("/start")));
            }
            UUID id = uuid(suffix);
            if ("PUT".equals(method)) {
                JsonObject json = object(body);
                return new TaskReply(200, service.saveAutoEatTask(id, string(json, "revision"),
                        autoEatSettings(json)));
            } else if ("DELETE".equals(method)) {
                return new TaskReply(200, service.deleteAutoEatTask(id, revision(body)));
            } else {
                throw methodNotAllowed("PUT, DELETE");
            }
        }
        if ("/v1/auto-classify-tasks".equals(path)) {
            if ("GET".equals(method)) {
                requireEmpty(body);
                return new TaskReply(200, service.autoClassifyTasks());
            } else if ("POST".equals(method)) {
                JsonObject json = object(body);
                json.remove("standingSubregionsEnabled");
                requireFieldsAny(
                        json,
                        autoClassifyFields(false),
                        autoClassifyRequiredFields(false)
                );
                var request = autoClassifyRequest(json);
                if (access != null) access.authorizeReference(request.followUpTaskRef());
                return new TaskReply(201, service.createAutoClassifyTask(request));
            } else {
                throw methodNotAllowed("GET, POST");
            }
        }
        if (path.startsWith("/v1/auto-classify-tasks/")) {
            String suffix = path.substring(
                    "/v1/auto-classify-tasks/".length()
            );
            if (suffix.endsWith("/start") || suffix.endsWith("/stop")) {
                requireMethod(method, "POST");
                boolean start = suffix.endsWith("/start");
                String idPart = suffix.substring(
                        0,
                        suffix.length() - (start ? 6 : 5)
                );
                UUID id = uuid(idPart);
                RevisionRequest revision = revision(body);
                return new TaskReply(200, start
                        ? service.startAutoClassifyTask(id, revision)
                        : service.stopAutoClassifyTask(id, revision));
            }
            UUID id = uuid(suffix);
            if ("PUT".equals(method)) {
                JsonObject json = object(body);
                json.remove("standingSubregionsEnabled");
                requireFieldsAny(
                        json,
                        autoClassifyFields(true),
                        autoClassifyRequiredFields(true)
                );
                var request = autoClassifyUpdateRequest(json);
                if (access != null) access.authorizeReference(request.followUpTaskRef());
                return new TaskReply(200, service.updateAutoClassifyTask(id, request));
            } else if ("DELETE".equals(method)) {
                return new TaskReply(200, service.deleteAutoClassifyTask(
                        id,
                        revision(body)
                ));
            } else {
                throw methodNotAllowed("PUT, DELETE");
            }
        }
        if (path.startsWith("/v1/tasks/")) {
            String suffix = path.substring("/v1/tasks/".length());
            if (suffix.endsWith("/start") || suffix.endsWith("/stop")) {
                requireMethod(method, "POST");
                UUID id = uuid(suffix.substring(0, suffix.lastIndexOf('/')));
                return new TaskReply(200, service.setRefreshTaskRunning(
                        id, revision(body), suffix.endsWith("/start")));
            }
            if (suffix.endsWith("/runs")) {
                requireMethod(method, "POST");
                UUID id = uuid(suffix.substring(0, suffix.length() - 5));
                JsonObject json = body.isBlank()
                        ? new JsonObject()
                        : object(body);
                requireFieldsAny(json, Set.of("priority"), Set.of());
                return new TaskReply(202, service.runTask(
                        id,
                        optionalPriority(json, "priority")
                ));
            }
            UUID id = uuid(suffix);
            if ("GET".equals(method)) {
                requireEmpty(body);
                return new TaskReply(200, service.task(id));
            } else if ("PUT".equals(method)) {
                JsonObject json = object(body);
                requireFieldsAny(
                        json,
                        Set.of(
                                "revision",
                                "name",
                                "priority",
                                "repeatWhenIdle",
                                "steps",
                                "interruptionMode",
                                "interruptionTaskRef",
                                "defaultInterruptionFlow",
                                "requeueAfterInterruption",
                                "folderId",
                                "cleanupPolicy",
                                "schedule"
                        ),
                        Set.of("revision", "steps")
                );
                var request = new TaskUpdateRequest(
                        string(json, "revision"),
                        optionalString(json, "name"),
                        optionalPriority(json, "priority"),
                        optionalBoolean(json, "repeatWhenIdle"),
                        steps(json),
                        optionalInterruptionMode(json),
                        optionalString(json, "interruptionTaskRef"),
                        optionalBoolean(json, "defaultInterruptionFlow"),
                        optionalBoolean(json, "requeueAfterInterruption"),
                        optionalUuid(json, "folderId"),
                        cleanupPolicy(json),
                        taskSchedule(json)
                );
                if (access != null) access.authorizeDefinition(request.steps(), request.interruptionTaskRef());
                return new TaskReply(200, service.updateTask(id, request));
            } else if ("DELETE".equals(method)) {
                return new TaskReply(200, service.deleteTask(id, revision(body)));
            } else {
                throw methodNotAllowed("GET, PUT, DELETE");
            }
        }
        throw new RequestFailure(404, "not_found", "Route not found");
    }

    private static dev.stowling.v2.model.TaskCleanupPolicy cleanupPolicy(JsonObject json) {
        if (!json.has("cleanupPolicy") || json.get("cleanupPolicy").isJsonNull()) return null;
        JsonObject policy = jsonObject(json.get("cleanupPolicy"), "cleanupPolicy");
        requireFieldsAny(policy, Set.of("destinationRef", "resumeMode", "emptyBoxRefs",
                "packingPositionRef", "emptyBoxWarehouse", "storageExperiments", "yieldMode"), Set.of());
        String yieldMode = optionalString(policy, "yieldMode");
        String mode = optionalString(policy, "resumeMode");
        try {
            return new dev.stowling.v2.model.TaskCleanupPolicy(
                    optionalString(policy, "destinationRef"), mode == null || mode.isBlank() ? null
                            : dev.stowling.v2.model.TaskResumeMode.valueOf(mode),
                    policy.has("emptyBoxRefs") ? stringArray(policy, "emptyBoxRefs") : List.of(),
                    optionalString(policy, "packingPositionRef"), emptyBoxWarehousePolicy(policy), storageExperiments(policy),
                    yieldMode == null ? null : dev.stowling.v2.model.TaskCleanupPolicy.YieldMode.valueOf(yieldMode));
        } catch (IllegalArgumentException exception) {
            throw invalid("cleanupPolicy: " + exception.getMessage());
        }
    }

    private static TaskStorageExperiments storageExperiments(JsonObject policy) {
        var value = policy.get("storageExperiments");
        if (value == null || value.isJsonNull()) return TaskStorageExperiments.OFF;
        var flags = jsonObject(value, "storageExperiments");
        requireFieldsAny(flags, TaskStorageExperiments.FIELDS, Set.of());
        return new TaskStorageExperiments(optionalBoolean(flags, "confirmedOverflowHandoff"),
                optionalBoolean(flags, "drainUnstackableOnStop"), optionalBoolean(flags, "verifyCleanupRetry"),
                optionalBoolean(flags, "checkPartialBoxDimension"), optionalBoolean(flags, "stopFoodAfterBatch"));
    }

    private static dev.stowling.v2.model.EmptyBoxWarehousePolicy emptyBoxWarehousePolicy(
            JsonObject policy) {
        var value = policy.get("emptyBoxWarehouse");
        if (value == null || value.isJsonNull()) return null;
        var boxes = jsonObject(value, "emptyBoxWarehouse");
        requireFieldsAny(boxes, Set.of("enabled", "warehouseRef", "retainInCache", "cacheLimit"),
                Set.of("enabled", "retainInCache"));
        return new dev.stowling.v2.model.EmptyBoxWarehousePolicy(
                optionalBoolean(boxes, "enabled"), optionalString(boxes, "warehouseRef"),
                optionalBoolean(boxes, "retainInCache"), optionalInteger(boxes, "cacheLimit"));
    }

    private static TaskRequest taskRequest(JsonObject json) {
        return new TaskRequest(
                optionalString(json, "name"),
                optionalPriority(json, "priority"),
                optionalBoolean(json, "repeatWhenIdle"),
                steps(json),
                optionalInterruptionMode(json),
                optionalString(json, "interruptionTaskRef"),
                optionalBoolean(json, "defaultInterruptionFlow"),
                optionalBoolean(json, "requeueAfterInterruption"),
                optionalUuid(json, "folderId"),
                cleanupPolicy(json),
                taskSchedule(json)
        );
    }

    private static dev.stowling.v2.model.TaskSchedule taskSchedule(JsonObject json) {
        if (!json.has("schedule")) {
            return null;
        }
        var value = jsonObject(json.get("schedule"), "schedule");
        requireFieldsAny(value, Set.of("mode", "time", "zoneId", "intervalMinutes"),
                Set.of("mode"));
        var mode = dev.stowling.v2.model.TaskSchedule.Mode.valueOf(string(value, "mode"));
        return new dev.stowling.v2.model.TaskSchedule(mode, optionalString(value, "time"),
                optionalString(value, "zoneId"), optionalInteger(value, "intervalMinutes"), null);
    }

    private static AutoEatTask.Settings autoEatSettings(JsonObject json) {
        Set<String> required = Set.of("revision", "foodItemId", "foodLevelThreshold",
                "intervalSeconds");
        requireFieldsAny(json, Set.of("revision", "name", "foodItemId", "coordinateId",
                "foodLevelThreshold", "intervalSeconds", "priority", "autoRefill",
                "refillCount", "categoryZoneId", "special", "sourceRef", "stopWhenFull"),
                required);
        UUID coordinate = optionalUuid(json, "coordinateId");
        UUID zone = optionalUuid(json, "categoryZoneId");
        String source = optionalString(json, "sourceRef");
        Boolean autoRefill = optionalBooleanValue(json, "autoRefill");
        Integer refillCount = optionalInteger(json, "refillCount");
        return new AutoEatTask.Settings(optionalString(json, "name"), string(json, "foodItemId"),
                coordinate, integer(json, "foodLevelThreshold"),
                integer(json, "intervalSeconds"), false,
                optionalPriority(json, "priority"), autoRefill == null
                        ? source != null || coordinate != null || zone != null
                        : autoRefill,
                refillCount == null
                        ? dev.stowling.v2.model.AutoEatOptions.DEFAULT_REFILL_COUNT : refillCount,
                zone, optionalBooleanValue(json, "special"), source,
                optionalBooleanValue(json, "stopWhenFull"));
    }

    private static AutoClassifyTaskRequest autoClassifyRequest(
            JsonObject json
    ) {
        AutoClassifyDetectionRequest detection = autoClassifyDetection(json);
        return new AutoClassifyTaskRequest(
                optionalString(json, "name"),
                optionalBooleanValue(json, "enabled"),
                optionalBooleanValue(json, "collectionEnabled"),
                optionalBooleanValue(json, "classificationEnabled"),
                detection,
                string(json, "cacheLocationRef"),
                autoClassifyAreas(json),
                optionalPriority(json, "collectionPriority"),
                optionalBooleanValue(json, "overflowEnabled"),
                cleanupPolicy(json),
                optionalString(json, "overflowDestinationRef"),
                cachePolicy(json),
                autoClassifyKind(json),
                optionalString(json, "followUpTaskRef"),
                optionalInteger(json, "followUpDelaySeconds"),
                optionalBooleanValue(json, "followUpEnabled"),
                remainderPolicy(json),
                optionalBooleanValue(json, "robotWarehouseMixedBoxes"),
                json.has("packingRecoveryStandBeforePlaceEnabled")
                        ? requiredBoolean(json, "packingRecoveryStandBeforePlaceEnabled") : null,
                json.has("sourceBoxPreprocessingEnabled")
                        ? requiredBoolean(json, "sourceBoxPreprocessingEnabled") : null
        );
    }

    private static AutoClassifyTaskUpdateRequest autoClassifyUpdateRequest(
            JsonObject json
    ) {
        AutoClassifyDetectionRequest detection = autoClassifyDetection(json);
        return new AutoClassifyTaskUpdateRequest(
                string(json, "revision"),
                optionalString(json, "name"),
                optionalBooleanValue(json, "enabled"),
                optionalBooleanValue(json, "collectionEnabled"),
                optionalBooleanValue(json, "classificationEnabled"),
                detection,
                string(json, "cacheLocationRef"),
                autoClassifyAreas(json),
                optionalPriority(json, "collectionPriority"),
                optionalBooleanValue(json, "overflowEnabled"),
                cleanupPolicy(json),
                optionalString(json, "overflowDestinationRef"),
                cachePolicy(json),
                autoClassifyKind(json),
                optionalString(json, "followUpTaskRef"),
                optionalInteger(json, "followUpDelaySeconds"),
                optionalBooleanValue(json, "followUpEnabled"),
                remainderPolicy(json),
                optionalBooleanValue(json, "robotWarehouseMixedBoxes"),
                json.has("packingRecoveryStandBeforePlaceEnabled")
                        ? requiredBoolean(json, "packingRecoveryStandBeforePlaceEnabled") : null,
                json.has("sourceBoxPreprocessingEnabled")
                        ? requiredBoolean(json, "sourceBoxPreprocessingEnabled") : null
        );
    }

    private static List<AutoClassifyAreaRequest> autoClassifyAreas(
            JsonObject json
    ) {
        List<AutoClassifyAreaRequest> result = new ArrayList<>();
        for (JsonElement value : array(json, "classificationAreas")) {
            JsonObject area = jsonObject(value, "classification area");
            // Accept the retired field from older clients without using a task-level policy.
            requireFieldsAny(area, Set.of("categoryZoneRef", "storagePolicy"),
                    Set.of("categoryZoneRef"));
            result.add(new AutoClassifyAreaRequest(string(area, "categoryZoneRef")));
        }
        return List.copyOf(result);
    }

    private static dev.stowling.v2.model.ClassificationRemainderPolicy remainderPolicy(
            JsonObject json) {
        if (!json.has("remainderPolicy") || json.get("remainderPolicy").isJsonNull()) return null;
        var policy = jsonObject(json.get("remainderPolicy"), "remainderPolicy");
        policy.remove("robotWarehouseFirstEnabled");
        requireFieldsAny(policy, Set.of("unclassifiableEnabled", "unclassifiableDestinationRef",
                "overflowEnabled", "overflowDestinationRef", "overflowPackingEnabled",
                "overflowDestinationRefs"),
                Set.of());
        if (policy.has("overflowDestinationRefs") && policy.get("overflowDestinationRefs").isJsonNull()) {
            throw invalid("overflowDestinationRefs must be an array");
        }
        return new dev.stowling.v2.model.ClassificationRemainderPolicy(
                optionalBoolean(policy, "unclassifiableEnabled"),
                optionalString(policy, "unclassifiableDestinationRef"),
                optionalBoolean(policy, "overflowEnabled"),
                optionalString(policy, "overflowDestinationRef"),
                optionalBoolean(policy, "overflowPackingEnabled"),
                policy.has("overflowDestinationRefs") ? stringArray(policy, "overflowDestinationRefs") : null);
    }

    private static dev.stowling.v2.model.CacheIntakePolicy cachePolicy(JsonObject json) {
        if (!json.has("cachePolicy") || json.get("cachePolicy").isJsonNull()) return null;
        JsonObject policy = jsonObject(json.get("cachePolicy"), "cachePolicy");
        requireFieldsAny(policy,
                Set.of("enabled", "mode", "thresholdPercent", "emptyBoxSourceRef", "packingMode"),
                Set.of("thresholdPercent"));
        try {
            String rawMode = optionalString(policy, "mode");
            var mode = rawMode == null
                    ? dev.stowling.v2.model.CacheIntakePolicy.Mode.PACK_FIRST
                    : dev.stowling.v2.model.CacheIntakePolicy.Mode.valueOf(rawMode);
            String rawPackingMode = optionalString(policy, "packingMode");
            var packingMode = rawPackingMode == null
                    ? dev.stowling.v2.model.CacheIntakePolicy.PackingMode.SAME_ITEM
                    : dev.stowling.v2.model.CacheIntakePolicy.PackingMode.valueOf(rawPackingMode);
            return new dev.stowling.v2.model.CacheIntakePolicy(
                    optionalBoolean(policy, "enabled"),
                    mode,
                    integer(policy, "thresholdPercent"),
                    optionalString(policy, "emptyBoxSourceRef"),
                    packingMode);
        } catch (IllegalArgumentException exception) {
            throw new V2ValidationException("请选择有效的缓存打包策略和 1 到 100 的容量百分比");
        }
    }

    private static AutoClassifyDetectionRequest autoClassifyDetection(
            JsonObject json
    ) {
        if (!json.has("detection") || json.get("detection").isJsonNull()) return null;
        JsonObject detection = jsonObject(
                json.get("detection"),
                "detection"
        );
        requireFieldsAny(
                detection,
                Set.of("coordinateRef", "pickupRadius", "intervalSeconds"),
                Set.of("coordinateRef")
        );
        return new AutoClassifyDetectionRequest(
                string(detection, "coordinateRef"),
                optionalInteger(detection, "pickupRadius"),
                optionalInteger(detection, "intervalSeconds")
        );
    }

    private static dev.stowling.v2.model.AutoClassifyDefinition.Kind autoClassifyKind(
            JsonObject json) {
        String kind = optionalString(json, "kind");
        return kind == null ? null : dev.stowling.v2.model.AutoClassifyDefinition.Kind.valueOf(kind);
    }

    private static Set<String> autoClassifyFields(boolean revision) {
        Set<String> fields = new java.util.HashSet<>(Set.of(
                "name",
                "enabled",
                "collectionEnabled",
                "classificationEnabled",
                "overflowEnabled",
                "overflowDestinationRef",
                "cleanupPolicy",
                "cachePolicy",
                "remainderPolicy",
                "robotWarehouseMixedBoxes",
                "packingRecoveryStandBeforePlaceEnabled", "sourceBoxPreprocessingEnabled",
                "kind",
                "followUpTaskRef",
                "followUpDelaySeconds",
                "followUpEnabled",
                "detection",
                "cacheLocationRef",
                "classificationAreas",
                "collectionPriority"
        ));
        if (revision) {
            fields.add("revision");
        }
        return Set.copyOf(fields);
    }

    private static Set<String> autoClassifyRequiredFields(boolean revision) {
        Set<String> fields = new java.util.HashSet<>(Set.of(
                "cacheLocationRef",
                "classificationAreas"
        ));
        if (revision) {
            fields.add("revision");
        }
        return Set.copyOf(fields);
    }

    private static TaskTriggerRequest taskTriggerRequest(
            JsonObject json,
            boolean revision
    ) {
        requireFieldsAny(
                json,
                triggerFields(revision),
                triggerRequiredFields(revision)
        );
        String coordinateId = optionalString(json, "coordinateId");
        return new TaskTriggerRequest(
                string(json, "name"),
                triggerType(json),
                uuid(string(json, "targetTaskId")),
                optionalPriority(json, "priority"),
                integer(json, "intervalTicks"),
                integer(json, "cooldownTicks"),
                coordinateId == null ? null : uuid(coordinateId),
                optionalString(json, "itemFilter"),
                optionalInteger(json, "foodLevelThreshold"),
                optionalUuid(json, "cacheRegionId")
        );
    }

    private static Set<String> triggerFields(boolean revision) {
        Set<String> fields = Set.of(
                "name",
                "type",
                "targetTaskId",
                "priority",
                "intervalTicks",
                "cooldownTicks",
                "coordinateId",
                "itemFilter",
                "foodLevelThreshold",
                "cacheRegionId"
        );
        if (!revision) {
            return fields;
        }
        Set<String> withRevision = new java.util.HashSet<>(fields);
        withRevision.add("revision");
        return Set.copyOf(withRevision);
    }

    private static Set<String> triggerRequiredFields(boolean revision) {
        return revision
                ? Set.of(
                        "revision",
                        "name",
                        "type",
                        "targetTaskId",
                        "intervalTicks",
                        "cooldownTicks"
                )
                : Set.of(
                        "name",
                        "type",
                        "targetTaskId",
                        "intervalTicks",
                        "cooldownTicks"
                );
    }

    private static TaskTriggerType triggerType(JsonObject json) {
        try {
            return TaskTriggerType.valueOf(
                    string(json, "type").trim().toUpperCase(Locale.ROOT)
            );
        } catch (IllegalArgumentException exception) {
            throw invalid(
                    "type must be DROPPED_ITEMS, "
                            + "FOOD_LEVEL_AT_OR_BELOW, or CACHE_UPDATED"
            );
        }
    }

    private static RegionRequest regionRequest(JsonObject json) {
        return new RegionRequest(
                string(json, "name"),
                integer(json, "firstX"),
                integer(json, "firstY"),
                integer(json, "firstZ"),
                integer(json, "secondX"),
                integer(json, "secondY"),
                integer(json, "secondZ"),
                regionStorageMode(json)
        );
    }

    private static Boolean regionStorageEnabled(JsonObject json) {
        return json.has("storageEnabled") ? requiredBoolean(json, "storageEnabled") : null;
    }

    private static RegionStorageMode regionStorageMode(JsonObject json) {
        String mode = optionalString(json, "storageMode");
        try {
            return mode == null ? null : RegionStorageMode.valueOf(mode);
        } catch (IllegalArgumentException exception) {
            throw invalid("storageMode must be NORMAL, BOX_MIXED or BOX_PURE");
        }
    }

    // Legacy editors omit controls they do not understand. An explicit false or [] still wins.
    private static void preserveCategorySettings(JsonObject json, dev.stowling.v2.model.CategoryZoneDefinition zone,
            dev.stowling.v2.scan.CategoryScanDefinition scan) {
        preserveRecognition(json, zone.categoryOptions());
        var prior = zone.scan() == null ? zone.bindings() : scan == null ? zone.scan().templates()
                : dev.stowling.v2.scan.CategoryRescan.defaultsForSave(zone.scan(), scan);
        var entries = array(json, "bindings");
        if (entries.size() != prior.size()) return;
        for (int index = 0; index < prior.size(); index++) {
            var binding = jsonObject(entries.get(index), "binding");
            var previous = prior.get(index);
            preserveRecognition(binding, previous.categoryOptions());
            if (!binding.has("ignoredMarkerBlockIds")) {
                binding.add("ignoredMarkerBlockIds", V2Json.gson().toJsonTree(previous.ignoredMarkerBlockIds()));
            }
            if (!binding.has("standingArea") && !binding.has("standingPlan") && previous.standingArea() != null) {
                binding.add("standingArea", V2Json.gson().toJsonTree(previous.standingArea()));
                binding.add("standingPlan", V2Json.gson().toJsonTree(previous.standingPlan()));
            }
        }
    }

    private static void preserveRecognition(JsonObject parent, dev.stowling.v2.model.CategoryZoneOptions previous) {
        var raw = parent.get("categoryOptions");
        if (previous == null || raw == null || !raw.isJsonObject()) return;
        var options = raw.getAsJsonObject();
        var prior = V2Json.gson().toJsonTree(previous).getAsJsonObject();
        for (var key : List.of("ignoreSupportBlock", "supportBlock", "ignoreMarkerPositions",
                "ignoredMarkerPositions", "ignoreRepeatedBlocks", "multiItemBindingsEnabled", "multiItemBindings")) {
            if (!options.has(key) && prior.has(key)) options.add(key, prior.get(key));
        }
    }

    private static CategoryZoneRequest categoryZoneRequest(JsonObject json) {
        dev.stowling.v2.config.CategoryStandingMigration.migrate(json);
        return new CategoryZoneRequest(
                string(json, "name"),
                categoryBindings(json),
                categoryExpansion(json),
                categoryOptions(json),
                areaBounds(json, "overallArea"),
                categoryScan(json, "scan"), dev.stowling.v2.config.SupportBlockJson.read(json)
        );
    }

    private static dev.stowling.v2.scan.CategoryScanDefinition categoryScan(JsonObject json, String field) {
        JsonElement value = json.get(field);
        dev.stowling.v2.config.CategoryScanJson.validate(value);
        if (value == null || value.isJsonNull()) return null;
        try {
            return V2Json.gson().fromJson(value, dev.stowling.v2.scan.CategoryScanDefinition.class);
        } catch (com.google.gson.JsonParseException | IllegalArgumentException exception) {
            throw new V2ValidationException("扫描配置无效，请核对母版范围和完整箱体", exception);
        }
    }

    private static CategoryZoneExpansionRequest categoryExpansion(
            JsonObject json
    ) {
        JsonElement value = json.get("expansion");
        if (value == null || value.isJsonNull()) {
            return null;
        }
        JsonObject expansion = jsonObject(value, "expansion");
        requireFields(
                expansion,
                Set.of(
                        "firstX",
                        "firstY",
                        "firstZ",
                        "secondX",
                        "secondY",
                        "secondZ",
                        "direction",
                        "step"
                )
        );
        return new CategoryZoneExpansionRequest(
                integer(expansion, "firstX"),
                integer(expansion, "firstY"),
                integer(expansion, "firstZ"),
                integer(expansion, "secondX"),
                integer(expansion, "secondY"),
                integer(expansion, "secondZ"),
                string(expansion, "direction"),
                integer(expansion, "step")
        );
    }

    private static List<CategoryBindingRequest> categoryBindings(
            JsonObject json
    ) {
        List<CategoryBindingRequest> result = new ArrayList<>();
        for (JsonElement value : array(json, "bindings")) {
            JsonObject binding = jsonObject(value, "binding");
            requireFieldsAny(
                    binding,
                    Set.of(
                            "markerFirstX",
                            "markerFirstY",
                            "markerFirstZ",
                            "markerSecondX",
                            "markerSecondY",
                            "markerSecondZ",
                            "storageFirstX",
                            "storageFirstY",
                            "storageFirstZ",
                            "storageSecondX",
                            "storageSecondY",
                            "storageSecondZ",
                            "ruleId",
                            "ignoredMarkerBlockIds",
                            "containerOverrides",
                            "standingArea",
                            "storagePolicy",
                            "wholeStorage",
                            "name",
                            "optionsEnabled",
                            "categoryOptions",
                            "standingPlan"
                    ),
                    Set.of(
                            "markerFirstX",
                            "markerFirstY",
                            "markerFirstZ",
                            "markerSecondX",
                            "markerSecondY",
                            "markerSecondZ",
                            "storageFirstX",
                            "storageFirstY",
                            "storageFirstZ",
                            "storageSecondX",
                            "storageSecondY",
                            "storageSecondZ",
                            "ruleId"
                    )
            );
            result.add(new CategoryBindingRequest(
                    integer(binding, "markerFirstX"),
                    integer(binding, "markerFirstY"),
                    integer(binding, "markerFirstZ"),
                    integer(binding, "markerSecondX"),
                    integer(binding, "markerSecondY"),
                    integer(binding, "markerSecondZ"),
                    integer(binding, "storageFirstX"),
                    integer(binding, "storageFirstY"),
                    integer(binding, "storageFirstZ"),
                    integer(binding, "storageSecondX"),
                    integer(binding, "storageSecondY"),
                    integer(binding, "storageSecondZ"),
                    string(binding, "ruleId"),
                    stringArray(binding, "ignoredMarkerBlockIds"),
                    containerOverrideRequests(binding),
                    standingArea(binding),
                    storagePolicy(binding),
                    optionalBoolean(binding, "wholeStorage"),
                    optionalString(binding, "name"),
                    optionalBooleanValue(binding, "optionsEnabled"),
                    categoryOptions(binding),
                    standingPlan(binding)
            ));
        }
        return List.copyOf(result);
    }

    private static dev.stowling.v2.model.CategoryZoneOptions categoryOptions(JsonObject parent) {
        JsonElement value = parent.get("categoryOptions");
        dev.stowling.v2.config.CategoryOptionsJson.validate(value);
        if (value == null || value.isJsonNull()) return null;
        try {
            return V2Json.gson().fromJson(value, dev.stowling.v2.model.CategoryZoneOptions.class);
        } catch (RuntimeException exception) {
            // Record-constructor wrappers include draft arguments; never expose their message.
            throw invalid("分类区设置无效，请检查选项、数值和绑定规则");
        }
    }

    private static dev.stowling.v2.model.StoragePolicy storagePolicy(JsonObject binding) {
        JsonElement value = binding.get("storagePolicy");
        if (value == null || value.isJsonNull()) {
            return dev.stowling.v2.model.StoragePolicy.DEFAULT;
        }
        JsonObject policy = jsonObject(value, "storagePolicy");
        requireFieldsAny(policy, Set.of("mode", "loosePercent", "allowPartialBoxes", "packingArea",
                        "refillLoose", "refillLooseFullBoxes", "looseSlots", "arrangement",
                        "partialBoxDestinationRef"),
                Set.of("mode", "allowPartialBoxes"));
        return V2Json.gson().fromJson(policy, dev.stowling.v2.model.StoragePolicy.class);
    }

    private static dev.stowling.v2.model.CategoryStandingPlan standingPlan(JsonObject binding) {
        JsonElement value = binding.get("standingPlan");
        dev.stowling.v2.config.CategoryStandingJson.validate(value);
        return value == null || value.isJsonNull() ? null : V2Json.gson().fromJson(value,
                dev.stowling.v2.model.CategoryStandingPlan.class);
    }

    private static dev.stowling.v2.model.AreaBounds standingArea(JsonObject binding) {
        return areaBounds(binding, "standingArea");
    }

    private static dev.stowling.v2.model.AreaBounds areaBounds(JsonObject parent, String key) {
        JsonElement value = parent.get(key);
        if (value == null || value.isJsonNull()) {
            return null;
        }
        JsonObject area = jsonObject(value, key);
        requireFields(area, Set.of("firstX", "firstY", "firstZ", "secondX", "secondY", "secondZ"));
        return new dev.stowling.v2.model.AreaBounds(integer(area, "firstX"), integer(area, "firstY"),
                integer(area, "firstZ"), integer(area, "secondX"), integer(area, "secondY"),
                integer(area, "secondZ"));
    }

    private static List<CategoryContainerOverrideRequest>
            containerOverrideRequests(JsonObject binding) {
        JsonElement value = binding.get("containerOverrides");
        if (value == null || value.isJsonNull()) {
            return List.of();
        }
        if (!value.isJsonArray()) {
            throw invalid("containerOverrides must be an array");
        }
        List<CategoryContainerOverrideRequest> result = new ArrayList<>();
        for (JsonElement item : value.getAsJsonArray()) {
            JsonObject override = jsonObject(item, "container override");
            requireFields(override, Set.of(
                    "storageX",
                    "storageY",
                    "storageZ",
                    "mode",
                    "itemIds"
            ));
            result.add(new CategoryContainerOverrideRequest(
                    integer(override, "storageX"),
                    integer(override, "storageY"),
                    integer(override, "storageZ"),
                    string(override, "mode"),
                    stringArray(override, "itemIds")
            ));
        }
        return List.copyOf(result);
    }

    static List<TaskStepRequest> steps(JsonObject json) {
        return taskStepList(json, "steps");
    }

    private static List<TaskStepRequest> taskStepList(
            JsonObject json,
            String key
    ) {
        JsonElement value = json.get(key);
        if (value == null || value.isJsonNull()) {
            return List.of();
        }
        if (!value.isJsonArray()) {
            throw invalid(key + " must be an array");
        }
        List<TaskStepRequest> result = new ArrayList<>();
        for (JsonElement item : value.getAsJsonArray()) {
            JsonObject step = jsonObject(item, "step");
            validateTaskStep(step);
            TaskStepKind kind = optionalStepKind(step);
            String moduleId = kind == TaskStepKind.ACTION
                    ? string(step, "moduleId")
                    : "";
            result.add(new TaskStepRequest(
                    optionalString(step, "id"),
                    kind,
                    moduleId,
                    parameters(step),
                    taskStepList(step, "steps"),
                    taskStepList(step, "otherwise")
            ));
        }
        return List.copyOf(result);
    }

    private static void validateTaskStep(JsonObject step) {
        requireFieldsAny(
                step,
                Set.of("id", "kind", "moduleId", "parameters", "steps", "otherwise"),
                Set.of("parameters")
        );
        if (step.has("kind")
                && !step.get("kind").isJsonPrimitive()) {
            throw invalid("kind must be a string");
        }
    }

    private static TaskStepKind optionalStepKind(JsonObject step) {
        String value = optionalString(step, "kind");
        if (value == null || value.isBlank()) {
            return TaskStepKind.ACTION;
        }
        try {
            return TaskStepKind.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw invalid("kind must be ACTION, IF, REPEAT, or CREATE_TASK");
        }
    }

    private static TaskInterruptionMode optionalInterruptionMode(
            JsonObject json
    ) {
        String value = optionalString(json, "interruptionMode");
        if (value == null || value.isBlank()) {
            return TaskInterruptionMode.DEFAULT;
        }
        try {
            return TaskInterruptionMode.valueOf(
                    value.trim().toUpperCase(Locale.ROOT)
            );
        } catch (IllegalArgumentException exception) {
            throw invalid("interruptionMode must be DEFAULT, CUSTOM, or NONE");
        }
    }

    private static Map<String, String> parameters(JsonObject step) {
        JsonObject values = object(step.get("parameters"), "parameters");
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : values.entrySet()) {
            if (!entry.getValue().isJsonPrimitive()
                    || !entry.getValue().getAsJsonPrimitive().isString()) {
                throw new RequestFailure(
                        400,
                        "invalid_request",
                        "parameter values must be strings"
                );
            }
            result.put(entry.getKey(), entry.getValue().getAsString());
        }
        return Map.copyOf(result);
    }

    private static RevisionRequest revision(String body) {
        JsonObject json = object(body);
        requireFields(json, Set.of("revision"));
        return new RevisionRequest(string(json, "revision"));
    }

    static JsonObject object(String body) {
        try {
            validateStrictJson(body);
            JsonElement value = JsonParser.parseString(body);
            if (!value.isJsonObject()) {
                throw invalid("body must be an object");
            }
            return value.getAsJsonObject();
        } catch (IOException | JsonParseException exception) {
            throw invalid("body must be valid JSON");
        }
    }

    private static void validateStrictJson(String body) throws IOException {
        JsonReader reader = new JsonReader(new StringReader(body));
        reader.setStrictness(Strictness.STRICT);
        validateJsonValue(reader);
        if (reader.peek() != JsonToken.END_DOCUMENT) {
            throw invalid("body must contain one JSON value");
        }
    }

    private static void validateJsonValue(JsonReader reader) throws IOException {
        switch (reader.peek()) {
            case BEGIN_OBJECT -> validateJsonObject(reader);
            case BEGIN_ARRAY -> validateJsonArray(reader);
            case STRING -> reader.nextString();
            case NUMBER -> reader.nextString();
            case BOOLEAN -> reader.nextBoolean();
            case NULL -> reader.nextNull();
            default -> throw invalid("body must be valid JSON");
        }
    }

    private static void validateJsonObject(JsonReader reader) throws IOException {
        reader.beginObject();
        Set<String> names = new java.util.HashSet<>();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if (!names.add(name)) {
                throw invalid("JSON object contains a duplicate field");
            }
            validateJsonValue(reader);
        }
        reader.endObject();
    }

    private static void validateJsonArray(JsonReader reader) throws IOException {
        reader.beginArray();
        while (reader.hasNext()) {
            validateJsonValue(reader);
        }
        reader.endArray();
    }

    static JsonObject object(JsonElement value, String name) {
        if (value == null || !value.isJsonObject()) {
            throw invalid(name + " must be an object");
        }
        return value.getAsJsonObject();
    }

    static JsonObject jsonObject(JsonElement value, String name) {
        return object(value, name);
    }

    static JsonArray array(JsonObject json, String key) {
        JsonElement value = json.get(key);
        if (value == null || !value.isJsonArray()) {
            throw invalid(key + " must be an array");
        }
        return value.getAsJsonArray();
    }

    private static List<String> stringArray(JsonObject json, String key) {
        JsonElement value = json.get(key);
        if (value == null || value.isJsonNull()) {
            return List.of();
        }
        if (!value.isJsonArray()) {
            throw invalid(key + " must be an array");
        }
        List<String> result = new ArrayList<>();
        for (JsonElement item : value.getAsJsonArray()) {
            if (!item.isJsonPrimitive()
                    || !item.getAsJsonPrimitive().isString()) {
                throw invalid(key + " must contain strings");
            }
            String text = item.getAsString().trim();
            if (text.isEmpty()) {
                throw invalid(key + " must not contain blank values");
            }
            result.add(text);
        }
        return List.copyOf(result);
    }

    static String string(JsonObject json, String key) {
        String value = optionalString(json, key);
        if (value == null || value.isBlank()) {
            throw invalid(key + " must not be blank");
        }
        return value;
    }

    static String optionalString(JsonObject json, String key) {
        JsonElement value = json.get(key);
        if (value == null || value.isJsonNull()) {
            return null;
        }
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw invalid(key + " must be a string");
        }
        return value.getAsString();
    }

    private static int integer(JsonObject json, String key) {
        JsonElement value = json.get(key);
        if (value == null || !value.isJsonPrimitive()
                || !value.getAsJsonPrimitive().isNumber()) {
            throw invalid(key + " must be an integer");
        }
        double number = value.getAsDouble();
        if (!Double.isFinite(number)
                || number != Math.rint(number)
                || number < Integer.MIN_VALUE
                || number > Integer.MAX_VALUE) {
            throw invalid(key + " must be a 32-bit integer");
        }
        return (int) number;
    }

    private static Integer optionalInteger(JsonObject json, String key) {
        JsonElement value = json.get(key);
        if (value == null || value.isJsonNull()) {
            return null;
        }
        return integer(json, key);
    }

    private static UUID optionalUuid(JsonObject json, String key) {
        String value = optionalString(json, key);
        return value == null ? null : uuid(value);
    }

    static boolean requiredBoolean(JsonObject json, String key) {
        if (!json.has(key) || json.get(key).isJsonNull()) throw invalid(key + " is required");
        return optionalBoolean(json, key);
    }

    private static boolean optionalBoolean(JsonObject json, String key) {
        JsonElement value = json.get(key);
        if (value == null || value.isJsonNull()) {
            return false;
        }
        if (!value.isJsonPrimitive()
                || !value.getAsJsonPrimitive().isBoolean()) {
            throw invalid(key + " must be a boolean");
        }
        return value.getAsBoolean();
    }

    private static Boolean optionalBooleanValue(JsonObject json, String key) {
        JsonElement value = json.get(key);
        if (value == null || value.isJsonNull()) {
            return null;
        }
        return optionalBoolean(json, key);
    }

    private static TaskPriority optionalPriority(
            JsonObject json,
            String key
    ) {
        String value = optionalString(json, key);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return TaskPriority.valueOf(
                    value.trim().toUpperCase(Locale.ROOT)
            );
        } catch (IllegalArgumentException exception) {
            throw invalid(
                    key + " must be BACKGROUND, NORMAL, or URGENT"
            );
        }
    }

    static void requireFields(JsonObject json, Set<String> required) {
        requireFieldsAny(json, required, required);
    }

    static void requireFieldsAny(
            JsonObject json,
            Set<String> allowed,
            Set<String> required
    ) {
        if (!allowed.containsAll(json.keySet())) {
            throw invalid("unknown JSON field");
        }
        if (!json.keySet().containsAll(required)) {
            throw invalid("missing required JSON field");
        }
    }

    private boolean coordinateCatalogRoute(HttpExchange exchange, String method, String path,
            String body, String route, boolean folder) throws IOException {
        if (!path.equals(route) && !path.startsWith(route + "/")) return false;
        boolean create = path.equals(route);
        boolean delete = "DELETE".equals(method) && !create;
        if (!delete) requireMethod(method, create ? "POST" : "PUT");
        JsonObject json = object(body);
        UUID id = create ? UUID.randomUUID() : pathUuid(path, route + "/");
        Set<String> fields = delete ? Set.of("revision")
                : folder ? Set.of("revision", "name") : Set.of("revision", "name", "members");
        requireFields(json, fields);
        String name = delete ? null : string(json, "name");
        var members = delete || folder ? List.<String>of() : stringArray(json, "members");
        var result = service.editCoordinateDirectory(string(json, "revision"), catalog -> {
            boolean present = folder ? catalog.folders().stream().anyMatch(item -> id.equals(item.id()))
                    : catalog.warehouses().stream().anyMatch(item -> id.equals(item.id()));
            if (!create && !present) throw new V2NotFoundException("坐标资源不存在");
            return folder ? catalog.editFolder(id, name) : catalog.editWarehouse(id, name, members);
        });
        sendJson(exchange, create ? 201 : 200, result);
        return true;
    }

    private static UUID pathUuid(String path, String prefix) {
        String value = path.substring(prefix.length());
        if (value.contains("/")) {
            throw new RequestFailure(404, "not_found", "Route not found");
        }
        return uuid(value);
    }

    static UUID uuid(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (!id.toString().equals(value.toLowerCase(Locale.ROOT))) {
                throw invalid("id must be a canonical UUID");
            }
            return id;
        } catch (IllegalArgumentException exception) {
            throw invalid("id must be a canonical UUID");
        }
    }

    static void requireEmpty(String body) {
        if (!body.isBlank()) {
            throw invalid("request body must be empty");
        }
    }

    static void requireMethod(String actual, String expected) {
        if (!expected.equals(actual)) {
            throw methodNotAllowed(expected);
        }
    }

    private static RequestFailure methodNotAllowed(String allowed) {
        return new RequestFailure(
                405,
                "method_not_allowed",
                "Allowed: " + allowed,
                allowed
        );
    }

    static RequestFailure invalid(String message) {
        return new RequestFailure(400, "invalid_request", message);
    }

    private static void previewSchematic(HttpExchange exchange) throws IOException {
        requireMethod(exchange.getRequestMethod(), "POST");
        var bytes = readBytes(exchange.getRequestBody(),
                dev.stowling.client.automation.LitematicMaterials.MAX_UPLOAD_BYTES);
        dev.stowling.client.automation.LitematicMaterials.Preview preview;
        try {
            preview = dev.stowling.client.automation.LitematicMaterials.read(
                    new java.io.ByteArrayInputStream(bytes));
        } catch (IOException | RuntimeException exception) {
            throw invalid("无法解析投影，请检查 .litematic 文件格式和大小");
        }
        if (!preview.items().isEmpty()) {
            dev.stowling.v2.model.MaterialRequirements.parse(
                    V2Json.gson().toJson(preview.items()));
        }
        sendJson(exchange, 200, preview);
    }

    private static String readBody(InputStream input, int limit) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(readBytes(input, limit)))
                    .toString();
        } catch (CharacterCodingException exception) {
            throw invalid("request body must be valid UTF-8");
        }
    }

    private static byte[] readBytes(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            total += count;
            if (total > limit) {
                throw new RequestFailure(
                        413,
                        "request_too_large",
                        "Request body is too large"
                );
            }
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private static void serveStatic(HttpExchange exchange, StaticContent content)
            throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())
                && !"HEAD".equals(exchange.getRequestMethod())) {
            throw methodNotAllowed("GET, HEAD");
        }
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", content.contentType());
        boolean versioned = !content.contentType().startsWith("text/html")
                && ("v=" + content.hash()).equals(exchange.getRequestURI().getRawQuery());
        headers.set("Cache-Control", versioned ? "private, max-age=31536000, immutable" : "no-cache");
        headers.set("Vary", "Accept-Encoding");
        headers.set("ETag", content.etag());
        if (matchesIfNoneMatch(exchange.getRequestHeaders(), content.etag())) {
            exchange.sendResponseHeaders(304, -1);
            return;
        }
        byte[] body = content.bytes();
        if (content.compressed() != null && acceptsGzip(exchange)) {
            body = content.compressed();
            headers.set("Content-Encoding", "gzip");
        }
        if ("HEAD".equals(exchange.getRequestMethod())) {
            headers.set("Content-Length", Integer.toString(body.length));
            exchange.sendResponseHeaders(200, -1);
            return;
        }
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    private static boolean matchesIfNoneMatch(Headers headers, String etag) {
        for (String value : headers.getOrDefault("If-None-Match", List.of())) {
            if (value.trim().equals("*")) {
                return true;
            }
            for (String part : value.split(",")) {
                String candidate = part.trim();
                if (candidate.startsWith("W/")) {
                    candidate = candidate.substring(2);
                }
                if (etag.equals(candidate)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void applySecurityHeaders(HttpExchange exchange) {
        Headers headers = exchange.getResponseHeaders();
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Frame-Options", "DENY");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set(
                "Content-Security-Policy",
                "default-src 'self'; "
                        + "script-src 'self'; "
                        + "style-src 'self'; "
                        + "img-src 'self' data:; "
                        + "connect-src 'self'; "
                        + "frame-ancestors 'none'; "
                        + "base-uri 'none'; "
                        + "form-action 'self'"
        );
    }

    private static void sendError(
            HttpExchange exchange,
            int status,
            String code,
            String message
    ) throws IOException {
        sendJson(exchange, status, new ErrorResponse(new ErrorBody(
                code,
                message,
                List.of()
        )));
    }

    private static void sendErrorQuietly(
            HttpExchange exchange,
            int status,
            String code,
            String message
    ) {
        sendJsonQuietly(exchange, status, new ErrorResponse(new ErrorBody(
                code,
                message,
                List.of()
        )));
    }

    static void sendJson(HttpExchange exchange, int status, Object value)
            throws IOException {
        byte[] bytes = V2Json.gson().toJson(value)
                .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", JSON_TYPE);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        if (status == 200 && bytes.length >= 1024 && acceptsGzip(exchange)
                && !exchange.getRequestURI().getPath().startsWith("/v1/auth/")) {
            bytes = gzip(bytes);
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            exchange.getResponseHeaders().set("Vary", "Accept-Encoding");
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static void sendJsonQuietly(HttpExchange exchange, int status, Object value) {
        try {
            sendJson(exchange, status, value);
        } catch (IOException | RuntimeException ignored) {
            // The client disconnected or the response was already committed.
        }
    }

    private static InetSocketAddress loopback(int port) {
        try {
            return new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port);
        } catch (IOException exception) {
            throw new IllegalStateException("IPv4 loopback is unavailable", exception);
        }
    }

    private Map<String, StaticContent> loadStaticContent() {
        String html = "text/html; charset=utf-8";
        String js = "text/javascript; charset=utf-8";
        return Map.ofEntries(
                Map.entry("/", read("stowling-web/index.html", html)),
                Map.entry("/index.html", read("stowling-web/index.html", html)),
                Map.entry("/coordinates.html", read("stowling-web/coordinates.html", html)),
                Map.entry("/category-zones.html", read("stowling-web/category-zones.html", html)),
                Map.entry("/tasks.html", read("stowling-web/tasks.html", html)),
                Map.entry("/theme.js", read("stowling-web/theme.js", js)),
                Map.entry("/common.js", read("stowling-web/common.js", js)),
                Map.entry("/storage.html", read("stowling-web/storage.html", html)),
                Map.entry("/storage.js", read("stowling-web/storage.js", js)),
                Map.entry("/backpack.html", read("stowling-web/backpack.html", html)),
                Map.entry("/backpack.js", read("stowling-web/backpack.js", js)),
                Map.entry("/backpack-model.js", read("stowling-web/backpack-model.js", js)),
                Map.entry("/dashboard.js", read("stowling-web/dashboard.js", js)),
                Map.entry("/coordinates.js", read("stowling-web/coordinates.js", js)),
                Map.entry("/coordinate-editor.js", read("stowling-web/coordinate-editor.js", js)),
                Map.entry("/coordinate-scan.js", read("stowling-web/coordinate-scan.js", js)),
                Map.entry("/scan-diagnostics.js", read("stowling-web/scan-diagnostics.js", js)),
                Map.entry("/coordinate-scan-canvas.js",
                        read("stowling-web/coordinate-scan-canvas.js", js)),
                Map.entry("/coordinate-scan-annotations.js",
                        read("stowling-web/coordinate-scan-annotations.js", js)),
                Map.entry("/coordinate-scan.css",
                        read("stowling-web/coordinate-scan.css", "text/css; charset=utf-8")),
                Map.entry("/category-standing-ui.js",
                        read("stowling-web/category-standing-ui.js", js)),
                Map.entry("/coordinate-editor-model.js",
                        read("stowling-web/coordinate-editor-model.js", js)),
                Map.entry("/coordinate-editor.css",
                        read("stowling-web/coordinate-editor.css", "text/css; charset=utf-8")),
                Map.entry(
                        "/category-zone-model.js",
                        read("stowling-web/category-zone-model.js", js)
                ),
                Map.entry(
                        "/category-zones.js",
                        read("stowling-web/category-zones.js", js)
                ),
                Map.entry(
                        "/coordinate-model.js",
                        read("stowling-web/coordinate-model.js", js)
                ),
                Map.entry(
                        "/region-model.js",
                        read("stowling-web/region-model.js", js)
                ),
                Map.entry("/tasks.js", read("stowling-web/tasks.js", js)),
                Map.entry("/task-autosave.js", read("stowling-web/task-autosave.js", js)),
                Map.entry("/warehouse-model.js", read("stowling-web/warehouse-model.js", js)),
                Map.entry("/resource-picker.js", read("stowling-web/resource-picker.js", js)),
                Map.entry("/task-select-ui.js", read("stowling-web/task-select-ui.js", js)),
                Map.entry(
                        "/pickup-task-settings.css",
                        read("stowling-web/pickup-task-settings.css", "text/css; charset=utf-8")
                ),
                Map.entry("/task-cleanup-settings.js",
                        read("stowling-web/task-cleanup-settings.js", js)),
                Map.entry("/empty-box-settings.js", read("stowling-web/empty-box-settings.js", js)),
                Map.entry("/classification-remainder-settings.js",
                        read("stowling-web/classification-remainder-settings.js", js)),
                Map.entry("/resource-browser.js", read("stowling-web/resource-browser.js", js)),
                Map.entry(
                        "/task-monitor-model.js",
                        read("stowling-web/task-monitor-model.js", js)
                ),
                Map.entry(
                        "/move-task-model.js",
                        read("stowling-web/move-task-model.js", js)
                ),
                Map.entry(
                        "/auto-classify-task-model.js",
                        read("stowling-web/auto-classify-task-model.js", js)
                ),
                Map.entry(
                        "/auto-eat-ui.js",
                        read("stowling-web/auto-eat-ui.js", js)
                ),
                Map.entry("/organize-zones-ui.js", read("stowling-web/organize-zones-ui.js", js)),
                Map.entry("/refresh-cache-ui.js", read("stowling-web/refresh-cache-ui.js", js)),
                Map.entry("/craft-restock-ui.js", read("stowling-web/craft-restock-ui.js", js)),
                Map.entry(
                        "/material-collection-ui.js",
                        read("stowling-web/material-collection-ui.js", js)
                ),
                Map.entry(
                        "/auto-classify-ui.js",
                        read("stowling-web/auto-classify-ui.js", js)
                ),
                Map.entry(
                        "/v2-task-model.js",
                        read("stowling-web/v2-task-model.js", js)
                ),
                Map.entry(
                        "/v2-trigger-model.js",
                        read("stowling-web/v2-trigger-model.js", js)
                ),
                Map.entry(
                        "/v2-task-editor.js",
                        read("stowling-web/v2-task-editor.js", js)
                ),
                Map.entry(
                        "/styles.css",
                        read("stowling-web/styles.css", "text/css; charset=utf-8")
                ),
                Map.entry(
                        "/workbench.css",
                        read("stowling-web/workbench.css", "text/css; charset=utf-8")
                ),
                Map.entry(
                        "/storage-policy-editor.js",
                        read("stowling-web/storage-policy-editor.js", js)
                ),
                Map.entry(
                        "/settings-ui.js",
                        read("stowling-web/settings-ui.js", js)
                ),
                Map.entry(
                        "/icon.svg",
                        read("assets/stowling/icon.svg", "image/svg+xml")
                ),
                Map.entry(
                        "/icon.png",
                        read("assets/stowling/icon.png", "image/png")
                )
        );
    }

    private StaticContent read(String name, String type) {
        return read(name, type, true);
    }

    private StaticContent read(String name, String type, boolean required) {
        try (InputStream input = V2ControlServer.class.getClassLoader()
                .getResourceAsStream(name)) {
            if (input == null) {
                if (!required) return null;
                throw new IllegalStateException("missing static resource: " + name);
            }
            return asset(input.readAllBytes(), type);
        } catch (IOException exception) {
            throw new IllegalStateException("cannot read static resource: " + name, exception);
        }
    }

    private static boolean acceptsGzip(HttpExchange exchange) {
        for (var header : exchange.getRequestHeaders().getOrDefault("Accept-Encoding", List.of())) {
            for (String encoding : header.split(",")) {
                if (encoding.trim().matches("(?i)gzip(?:\\s*;\\s*q=(?:1(?:\\.0+)?|0\\.(?!0+$)\\d+))?")) return true;
            }
        }
        return false;
    }

    private static byte[] gzip(byte[] bytes) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var gzip = new java.util.zip.GZIPOutputStream(out)) {
            gzip.write(bytes);
        }
        return out.toByteArray();
    }

    private static StaticContent asset(byte[] bytes, String type) throws IOException {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            String hash = java.util.HexFormat.of().formatHex(digest, 0, 16);
            byte[] compressed = type.startsWith("text/") && bytes.length >= 512 ? gzip(bytes) : null;
            return new StaticContent(bytes, type, hash, compressed);
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private StaticContent versionedPage(StaticContent page, Map<String, StaticContent> files) {
        String html = new String(page.bytes(), StandardCharsets.UTF_8);
        var urls = java.util.regex.Pattern.compile("(?:src|href)=\"(/[-.\\w]+\\.(?:css|js|png|svg))\"");
        html = urls.matcher(html).replaceAll(match -> {
            var file = files.get(match.group(1));
            return file == null ? match.group() : match.group().replace("\"" + match.group(1) + "\"",
                    "\"" + match.group(1) + "?v=" + file.hash() + "\"");
        });
        html = html.replace("<body data-page=", "<body data-web=\"" + staticResourceSession + "\" data-page=");
        try {
            return asset(html.getBytes(StandardCharsets.UTF_8), page.contentType());
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private record StaticContent(byte[] bytes, String contentType, String hash, byte[] compressed) {
        String etag() { return "\"" + hash + "\""; }
    }

    private record ErrorResponse(ErrorBody error) {
    }

    private record ErrorBody(String code, String message, List<String> taskNames) {
    }

    static final class RequestFailure extends RuntimeException {
        private final int status;
        private final String code;
        private final String allow;

        RequestFailure(int status, String code, String message) {
            this(status, code, message, null);
        }

        private RequestFailure(
                int status,
                String code,
                String message,
                String allow
        ) {
            super(message);
            this.status = status;
            this.code = code;
            this.allow = allow;
        }
    }

    private static final class ControlThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();

        @Override
        public Thread newThread(Runnable task) {
            Thread thread = new Thread(
                    task,
                    "stowling-v2-control-" + sequence.incrementAndGet()
            );
            thread.setDaemon(true);
            return thread;
        }
    }
}
