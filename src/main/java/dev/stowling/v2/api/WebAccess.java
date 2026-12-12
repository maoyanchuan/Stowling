package dev.stowling.v2.api;

import dev.stowling.v2.control.TaskStepRequest;
import dev.stowling.v2.control.AutoClassifyTask;
import dev.stowling.v2.control.TaskListResponse;
import dev.stowling.v2.control.V2ControlService;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskStepKind;
import dev.stowling.v2.runtime.TaskRunManager;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static dev.stowling.v2.api.V2ControlServer.RequestFailure;
import static dev.stowling.v2.api.V2ControlServer.uuid;
import static dev.stowling.v2.api.WebPermissions.Module.AUTO_CLASSIFY;
import static dev.stowling.v2.api.WebPermissions.Module.AUTO_EAT;
import static dev.stowling.v2.api.WebPermissions.Module.BACKPACK;
import static dev.stowling.v2.api.WebPermissions.Module.COORDINATES;
import static dev.stowling.v2.api.WebPermissions.Module.DASHBOARD;
import static dev.stowling.v2.api.WebPermissions.Module.MATERIAL;
import static dev.stowling.v2.api.WebPermissions.Module.STORAGE;

final class WebAccess {
    private final WebPermissions grants;
    private final V2ControlService service;
    private final TaskRunManager taskRuns;
    private Map<UUID, WebPermissions.Module> specialTasks;
    private final Map<UUID, Set<UUID>> relatedRuns = new HashMap<>();
    private final Set<UUID> listening = new HashSet<>();

    WebAccess(WebPermissions grants, V2ControlService service, TaskRunManager taskRuns) {
        this.grants = grants;
        this.service = service;
        this.taskRuns = taskRuns;
    }

    static RequestFailure forbidden() {
        return new RequestFailure(403, "forbidden", "权限不足");
    }

    boolean pageAllowed(String path) {
        return switch (path) {
            case "/", "/index.html" -> grants.allows(DASHBOARD, "view");
            case "/tasks.html" -> grants.hasTasks();
            case "/backpack.html" -> grants.allows(BACKPACK, "view");
            case "/storage.html" -> grants.allows(STORAGE, "view");
            case "/coordinates.html", "/category-zones.html" -> grants.allows(COORDINATES, "view");
            case "/accounts.html", "/accounts.js" -> false;
            default -> true;
        };
    }

    void authorize(String method, String path) {
        if (!allowed(method, path)) throw forbidden();
    }

    boolean canSeeVersion(String domain) {
        return switch (domain) {
            case "runtime" -> allowed("GET", "/v1/task-runs");
            case "anomalies" -> allowed("GET", "/v1/task-anomalies");
            case "diagnostics" -> allowed("GET", "/v1/task-diagnostics");
            case "scans" -> allowed("GET", "/v1/category-zones/scan-diagnostics");
            case "config" -> allowed("GET", "/v1/coordinate-resources");
            case "backpack" -> allowed("GET", "/v1/player-inventory");
            case "warehouse" -> allowed("GET", "/v1/warehouse-inventory");
            case "auth" -> true; // Every signed-in user can read their session and grants.
            default -> false;
        };
    }

    private boolean allowed(String method, String path) {
        if (method.equals("GET")) {
            return switch (path) {
                case "/v1/status", "/v1/sync-versions", "/v1/sync-events" -> true;
                case "/v1/task-anomalies" -> grants.allows(DASHBOARD, "view");
                case "/v1/task-runs" -> grants.hasTasks() || grants.allows(DASHBOARD, "view");
                case "/v1/inventory", "/v1/warehouse-inventory" -> grants.allows(STORAGE, "view");
                case "/v1/player-inventory" -> grants.allows(BACKPACK, "view");
                case "/v1/coordinates", "/v1/regions", "/v1/category-zones", "/v1/category-rules",
                     "/v1/coordinate-resources", "/v1/category-zones/scan-diagnostics" ->
                        grants.hasTasks() || grants.allows(COORDINATES, "view");
                case "/v1/tasks", "/v1/task-modules", "/v1/task-folders", "/v1/task-triggers",
                     "/v1/task-diagnostics" -> grants.hasTasks();
                case "/v1/auto-classify-tasks" -> grants.allows(AUTO_CLASSIFY, "view");
                case "/v1/material-catalog" -> grants.allows(MATERIAL, "view");
                case "/v1/auto-eat-tasks", "/v1/auto-eat-foods" -> grants.allows(AUTO_EAT, "view");
                default -> path.matches("/v1/material-history/[^/]+") && grants.allows(MATERIAL, "view")
                        || path.startsWith("/v1/player-inventory/icons/")
                        || path.matches("/v1/category-zones/scan-diagnostics/[^/]+")
                        && (grants.hasTasks() || grants.allows(COORDINATES, "view"))
                        || path.matches("/v1/(coordinates|regions|category-zones)/[^/]+") && grants.allows(COORDINATES, "view")
                        || path.matches("/v1/(tasks|task-runs|task-diagnostics/(run|since))/[^/]+") && grants.hasTasks();
            };
        }
        if (path.equals("/v1/player-inventory")) return method.equals("PUT") && grants.allows(BACKPACK, "edit");
        if (path.equals("/v1/schematic-materials")) return method.equals("POST") && grants.allows(MATERIAL, "run");
        if (path.equals("/v1/category-zones/scan-diagnostics") || path.startsWith("/v1/category-zones/scan-diagnostics/")) {
            return false;
        }
        if (path.matches("/v1/(coordinates|regions|category-zones|coordinate-resources|coordinate-folders|warehouses)(/[^/]+)?")) {
            return Set.of("POST", "PUT", "DELETE").contains(method) && grants.allows(COORDINATES, "edit");
        }
        if (path.matches("/v1/tasks/[^/]+/(runs|start)")) return method.equals("POST") && grants.hasTasks();
        if (path.matches("/v1/tasks(/[^/]+)?")) return taskEditMethod(method, path) && grants.hasTasks();
        var module = path.startsWith("/v1/auto-eat-tasks") ? AUTO_EAT : AUTO_CLASSIFY;
        if (path.matches("/v1/(auto-eat-tasks|auto-classify-tasks)/[^/]+/start")) {
            return method.equals("POST") && grants.allows(module, "run");
        }
        return path.matches("/v1/(auto-eat-tasks|auto-classify-tasks)(/[^/]+)?")
                && taskEditMethod(method, path) && grants.allows(module, "edit");
    }

    private static boolean taskEditMethod(String method, String path) {
        return path.lastIndexOf('/') == 3 ? method.equals("POST") : method.equals("PUT") || method.equals("DELETE");
    }

    private void loadSpecialTasks() {
        if (specialTasks != null) return;
        specialTasks = new HashMap<>();
        for (var task : service.autoEatTasks().items()) {
            specialTasks.put(task.id(), AUTO_EAT);
            if (task.settings().enabled()) listening.add(task.id());
        }
        for (AutoClassifyTask task : service.autoClassifyTasks().items()) {
            Set<UUID> owned = new HashSet<>();
            owned.add(task.id());
            Stream.of(task.collectionTaskRef(), task.classificationTaskRef(), task.interruptionTaskRef())
                    .filter(java.util.Objects::nonNull).map(ref -> ResourceReference.parse(ref).uuid()).forEach(owned::add);
            for (UUID id : owned) {
                specialTasks.put(id, AUTO_CLASSIFY);
                relatedRuns.put(id, owned);
                if (task.enabled()) listening.add(id);
            }
        }
    }

    private WebPermissions.Module resolveTaskModule(TaskDefinition task) {
        loadSpecialTasks();
        if (specialTasks.containsKey(task.id())) return specialTasks.get(task.id());
        if (task.steps().size() != 1) return null;
        var step = task.steps().getFirst();
        return step.kind() == TaskStepKind.ACTION && step.steps().isEmpty() && step.otherwise().isEmpty()
                ? WebPermissions.Module.resolveTaskModule(step.moduleId()) : null;
    }

    TaskListResponse visible(TaskListResponse response) {
        var visible = response.tasks().stream().filter(t -> grants.allows(resolveTaskModule(t), "view")).toList();
        var ids = visible.stream().map(TaskDefinition::id).collect(java.util.stream.Collectors.toSet());
        var schedules = new HashMap<>(response.schedules());
        schedules.keySet().retainAll(ids);
        var enabled = new HashSet<>(response.enabledSchedules());
        enabled.retainAll(ids);
        return new TaskListResponse(response.revision(), response.taskId(), visible, schedules, enabled);
    }

    void authorizeTask(String method, String path) {
        String[] parts = path.substring(4).split("/", -1);
        boolean generic = parts[0].equals("tasks");
        UUID id = parts.length > 1 ? uuid(parts[1]) : null;
        if (generic && id != null) {
            String level = parts.length == 3 ? "run" : method.equals("GET") ? "view" : "edit";
            if (!grants.allows(resolveTaskModule(service.task(id)), level)) throw forbidden();
        }
        if (id != null && (method.equals("PUT") || method.equals("DELETE"))) protectRunning(id);
    }

    void authorizeDefinition(List<TaskStepRequest> steps, String interruptionTaskRef) {
        if (steps.size() != 1) throw forbidden();
        var step = steps.getFirst();
        if (step.kind() != TaskStepKind.ACTION || !step.steps().isEmpty() || !step.otherwise().isEmpty()
                || !grants.allows(WebPermissions.Module.resolveTaskModule(step.moduleId()), "edit")) throw forbidden();
        authorizeReference(interruptionTaskRef);
    }

    void authorizeReference(String reference) {
        if (reference == null || reference.isBlank()) return;
        var target = service.task(ResourceReference.parse(reference).uuid());
        if (!grants.allows(resolveTaskModule(target), "run")) throw forbidden();
    }

    private void protectRunning(UUID id) {
        loadSpecialTasks();
        Set<UUID> ids = relatedRuns.getOrDefault(id, Set.of(id));
        boolean active = ids.stream().anyMatch(taskRuns::hasPendingTask);
        if (active || listening.contains(id) || service.tasks().enabledSchedules().contains(id)) {
            throw new RequestFailure(403, "running_task_protected", "任务正在运行或已启用监听，请联系管理员");
        }
    }
}
