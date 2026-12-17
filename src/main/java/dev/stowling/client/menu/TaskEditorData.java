package dev.stowling.client.menu;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import dev.stowling.v2.control.AutoClassifyAreaRequest;
import dev.stowling.v2.control.AutoClassifyDetectionRequest;
import dev.stowling.v2.control.AutoClassifyTask;
import dev.stowling.v2.control.AutoClassifyTaskRequest;
import dev.stowling.v2.control.AutoEatTask;
import dev.stowling.v2.control.RevisionRequest;
import dev.stowling.v2.control.TaskRequest;
import dev.stowling.v2.control.TaskStepRequest;
import dev.stowling.v2.control.V2ControlService;
import dev.stowling.v2.control.V2ControlService.CoordinateDirectory;
import dev.stowling.v2.model.AutoClassifyDefinition.Kind;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.model.TaskTriggerDefinition;
import dev.stowling.v2.runtime.TaskRunSnapshot;
import dev.stowling.v2.runtime.TaskRunState;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

final class TaskEditorData {
    private static final Gson GSON = new Gson();
    private static final Type STRING_LIST = new TypeToken<List<String>>() {}.getType();
    private static final Type INT_MAP =
            new TypeToken<LinkedHashMap<String, Integer>>() {}.getType();
    private static final Type INT_LIST = new TypeToken<List<Integer>>() {}.getType();
    private static final Type SOURCE_LIST = new TypeToken<List<RestockSource>>() {}.getType();

    private TaskEditorData() {}

    enum TaskType {
        MOVE("move", "移动"),
        AUTO_EAT("auto_eat", "进食"),
        PICKUP("pickup", "拾取"),
        CLASSIFICATION("classification", "分类"),
        COMBINED("combined", "组合"),
        REFRESH_CACHE("refresh_cache", "刷新"),
        ORGANIZE_ZONES("organize_zones", "整理"),
        COLLECT_MATERIALS("collect_materials", "收集"),
        CRAFT_RESTOCK("craft_restock", "补货"),
        GENERIC("generic", "流程");

        private final String key;
        private final String shortLabel;

        TaskType(String key, String shortLabel) {
            this.key = key;
            this.shortLabel = shortLabel;
        }

        String key() {
            return key;
        }

        String shortLabel() {
            return shortLabel;
        }
    }

    record RestockSource(String kind, String ref) {}

    record TaskEntry(UUID id, String name, TaskType type, UUID folderId, String folderName,
            String state, String message, TaskMenuData.Command command, UUID runId) {
        boolean matches(String query) {
            if (query == null || query.isBlank()) {
                return true;
            }
            String q = query.strip().toLowerCase(Locale.ROOT);
            return (name + " " + folderName + " " + type.shortLabel() + " " + message)
                    .toLowerCase(Locale.ROOT).contains(q);
        }
    }

    static TaskType classifyRegularTask(TaskDefinition task) {
        if (task == null || task.steps() == null || task.steps().size() != 1) {
            return TaskType.GENERIC;
        }
        String moduleId = task.steps().getFirst().moduleId();
        if (moduleId == null) {
            return TaskType.GENERIC;
        }
        return switch (moduleId) {
            case "MOVE_TO_COORDINATE" -> TaskType.MOVE;
            case "REFRESH_CONTAINER_CACHE" -> TaskType.REFRESH_CACHE;
            case "ORGANIZE_CATEGORY_ZONES" -> TaskType.ORGANIZE_ZONES;
            case "COLLECT_SCHEMATIC_MATERIALS" -> TaskType.COLLECT_MATERIALS;
            case "AUTO_CRAFT_RESTOCK" -> TaskType.CRAFT_RESTOCK;
            default -> TaskType.GENERIC;
        };
    }

    static List<TaskEntry> listAll(V2ControlService controls) {
        var runData = controls.taskRuns();
        var pending = new LinkedHashMap<UUID, TaskRunSnapshot>();
        for (var run : runData.runs()) {
            if (isActive(run.state())) {
                pending.putIfAbsent(run.taskId(), run);
            }
        }
        for (var run : runData.queue()) {
            pending.put(run.taskId(), run);
        }

        Map<UUID, String> folderNames = new HashMap<>();
        for (var folder : controls.taskFolders().folders()) {
            folderNames.put(folder.id(), folder.name());
        }

        var result = new ArrayList<TaskEntry>();
        var special = new HashSet<UUID>();

        var eatResp = controls.autoEatTasks();
        for (var task : eatResp.items()) {
            special.add(task.id());
            var run = pending.get(task.id());
            var row = buildToggleRow(task.id(), task.settings().name(),
                    TaskMenuData.Action.EAT, eatResp.revision(),
                    task.settings().enabled(), run, true);
            result.add(new TaskEntry(task.id(), task.settings().name(), TaskType.AUTO_EAT,
                    null, "", row.state(), row.message(), row.command(), row.runId()));
        }

        var classifyResp = controls.autoClassifyTasks();
        for (var task : classifyResp.items()) {
            special.add(task.id());
            var run = pending.get(task.id());
            var type = switch (task.kind()) {
                case PICKUP -> TaskType.PICKUP;
                case CLASSIFICATION -> TaskType.CLASSIFICATION;
                case COMBINED -> TaskType.COMBINED;
            };
            boolean listener = task.kind() != Kind.CLASSIFICATION;
            var row = buildToggleRow(task.id(), task.name(),
                    TaskMenuData.Action.CLASSIFY, classifyResp.revision(),
                    listener && task.enabled(), run, listener);
            result.add(new TaskEntry(task.id(), task.name(), type,
                    null, "", row.state(), row.message(), row.command(), row.runId()));
        }

        var saved = controls.tasks();
        for (var task : saved.tasks()) {
            if (special.contains(task.id())) {
                continue;
            }
            var run = pending.get(task.id());
            var type = classifyRegularTask(task);
            String folder = task.folderId() == null ? ""
                    : folderNames.getOrDefault(task.folderId(), "");
            if (TaskTriggerDefinition.supportsSchedule(task)) {
                var row = buildToggleRow(task.id(), task.name(),
                        TaskMenuData.Action.SCHEDULE, saved.revision(),
                        saved.enabledSchedules().contains(task.id()), run,
                        saved.schedules().containsKey(task.id()));
                result.add(new TaskEntry(task.id(), task.name(), type,
                        task.folderId(), folder, row.state(), row.message(),
                        row.command(), row.runId()));
            } else if (run != null) {
                var cmd = runCommand(run);
                String msg = run.message() == null ? "" : run.message();
                result.add(new TaskEntry(task.id(), task.name(), type,
                        task.folderId(), folder, run.state().name(), msg, cmd, run.runId()));
            } else {
                var cmd = new TaskMenuData.Command(
                        TaskMenuData.Action.RUN, task.id(), null, true, "run");
                result.add(new TaskEntry(task.id(), task.name(), type,
                        task.folderId(), folder, "READY", "", cmd, null));
            }
        }
        return List.copyOf(result);
    }

    static void copyTask(V2ControlService controls, TaskEntry entry) {
        String copyName = entry.name() + " 副本";
        switch (entry.type()) {
            case AUTO_EAT -> {
                var list = controls.autoEatTasks();
                var target = list.items().stream().filter(t -> t.id().equals(entry.id()))
                        .findFirst().orElse(null);
                if (target != null) {
                    var s = target.settings();
                    var next = new AutoEatTask.Settings(
                            copyName, s.foodItemId(), s.coordinateId(),
                            s.foodLevelThreshold(), s.intervalSeconds(), false,
                            s.priority(), s.autoRefill(), s.refillCount(),
                            s.categoryZoneId(), s.special());
                    controls.saveAutoEatTask(null, list.revision(), next);
                }
            }
            case PICKUP, CLASSIFICATION, COMBINED -> {
                var list = controls.autoClassifyTasks();
                var target = list.items().stream().filter(t -> t.id().equals(entry.id()))
                        .findFirst().orElse(null);
                if (target != null) {
                    controls.createAutoClassifyTask(toCreateRequest(target, copyName));
                }
            }
            default -> {
                var list = controls.tasks();
                var target = list.tasks().stream().filter(t -> t.id().equals(entry.id()))
                        .findFirst().orElse(null);
                if (target != null) {
                    var schedule = list.schedules().get(target.id());
                    controls.createTask(new TaskRequest(
                            copyName, target.priority(), target.repeatWhenIdle(),
                            toStepRequests(target.steps(), false),
                            target.interruptionMode(), target.interruptionTaskRef(),
                            target.defaultInterruptionFlow(), target.requeueAfterInterruption(),
                            target.folderId(), target.cleanupPolicy(), schedule));
                }
            }
        }
    }

    static void deleteTask(V2ControlService controls, TaskEntry entry) {
        switch (entry.type()) {
            case AUTO_EAT -> controls.deleteAutoEatTask(entry.id(),
                    new RevisionRequest(controls.autoEatTasks().revision()));
            case PICKUP, CLASSIFICATION, COMBINED -> controls.deleteAutoClassifyTask(entry.id(),
                    new RevisionRequest(controls.autoClassifyTasks().revision()));
            default -> controls.deleteTask(entry.id(),
                    new RevisionRequest(controls.tasks().revision()));
        }
    }

    static AutoClassifyTaskRequest toCreateRequest(AutoClassifyTask src, String newName) {
        var det = src.detection() == null ? null : new AutoClassifyDetectionRequest(
                src.detection().coordinateRef(), src.detection().pickupRadius(),
                src.detection().intervalSeconds());
        List<AutoClassifyAreaRequest> areas = src.classificationAreas() == null ? List.of()
                : src.classificationAreas().stream()
                        .map(a -> new AutoClassifyAreaRequest(a.categoryZoneRef())).toList();
        return new AutoClassifyTaskRequest(
                newName, false, src.collectionEnabled(), src.classificationEnabled(),
                det, src.cacheLocationRef(), areas, src.collectionPriority(),
                src.overflowEnabled(), src.cleanupPolicy(), src.overflowDestinationRef(),
                src.cachePolicy(), src.kind(), src.followUpTaskRef(),
                src.followUpDelaySeconds(), src.followUpEnabled(), src.remainderPolicy(),
                src.robotWarehouseMixedBoxes(), src.packingRecoveryStandBeforePlaceEnabled(),
                src.sourceBoxPreprocessingEnabled());
    }

    static List<TaskStepRequest> toStepRequests(List<TaskStep> steps, boolean keepIds) {
        if (steps == null || steps.isEmpty()) {
            return List.of();
        }
        List<TaskStepRequest> out = new ArrayList<>(steps.size());
        for (var step : steps) {
            out.add(new TaskStepRequest(
                    keepIds && step.id() != null ? step.id().toString() : null,
                    step.kind(),
                    step.moduleId(),
                    step.parameters(),
                    toStepRequests(step.steps(), keepIds),
                    toStepRequests(step.otherwise(), keepIds)));
        }
        return List.copyOf(out);
    }

    static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = GSON.fromJson(json, STRING_LIST);
            return parsed == null ? List.of() : parsed.stream()
                    .filter(v -> v != null && !v.isBlank()).distinct().toList();
        } catch (RuntimeException error) {
            return List.of();
        }
    }

    static String toJsonStringList(List<String> values) {
        return GSON.toJson(values == null ? List.of() : values);
    }

    static Map<String, Integer> parseIntMap(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Integer> parsed = GSON.fromJson(json, INT_MAP);
            return parsed == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parsed);
        } catch (RuntimeException error) {
            return new LinkedHashMap<>();
        }
    }

    static String toJsonIntMap(Map<String, Integer> values) {
        return GSON.toJson(values == null ? Map.of() : values);
    }

    static List<Integer> parseIntList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<Integer> parsed = GSON.fromJson(json, INT_LIST);
            return parsed == null ? List.of() : parsed;
        } catch (RuntimeException error) {
            return List.of();
        }
    }

    static String toJsonIntList(List<Integer> values) {
        return GSON.toJson(values == null ? List.of() : values);
    }

    static List<RestockSource> parseRestockSources(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<RestockSource> parsed = GSON.fromJson(json, SOURCE_LIST);
            return parsed == null ? List.of() : parsed;
        } catch (RuntimeException error) {
            return List.of();
        }
    }

    static String toJsonRestockSources(List<RestockSource> sources) {
        return GSON.toJson(sources == null ? List.of() : sources);
    }

    static String resolveRefLabel(CoordinateDirectory directory, String ref) {
        if (ref == null || ref.isBlank()) {
            return "未选择";
        }
        if (directory == null) {
            return ref;
        }
        int colon = ref.indexOf(':');
        if (colon < 0) {
            return ref;
        }
        String prefix = ref.substring(0, colon);
        String idStr = ref.substring(colon + 1);
        UUID id;
        try {
            id = UUID.fromString(idStr);
        } catch (IllegalArgumentException error) {
            return ref;
        }
        return switch (prefix) {
            case "coordinate" -> directory.coordinates().stream()
                    .filter(p -> id.equals(p.id())).findFirst()
                    .map(p -> "[点] " + p.name()).orElse(ref);
            case "region" -> directory.regions().stream()
                    .filter(r -> id.equals(r.id())).findFirst()
                    .map(r -> "[区] " + r.name()).orElse(ref);
            case "category-zone" -> directory.categoryZones().stream()
                    .filter(z -> id.equals(z.id())).findFirst()
                    .map(z -> "[分类] " + z.name()).orElse(ref);
            case "folder" -> LocationMenuData.folders(directory).stream()
                    .filter(f -> id.equals(f.id())).findFirst()
                    .map(f -> "[文件夹] " + f.name()).orElse(ref);
            case "warehouse" -> LocationMenuData.warehouses(directory).stream()
                    .filter(w -> id.equals(w.id())).findFirst()
                    .map(w -> "[仓库] " + w.name()).orElse(ref);
            default -> ref;
        };
    }

    static String summarizeRefs(CoordinateDirectory directory, List<String> refs) {
        if (refs == null || refs.isEmpty()) {
            return "未选择";
        }
        if (refs.size() == 1) {
            return resolveRefLabel(directory, refs.getFirst());
        }
        return "已选 " + refs.size() + " 项（" + resolveRefLabel(directory, refs.getFirst()) + " 等）";
    }

    static String restockKindForRef(String ref) {
        if (ref == null) {
            return "CHEST";
        }
        if (ref.startsWith("coordinate:")) {
            return "CHEST";
        }
        if (ref.startsWith("region:")) {
            return "REGION";
        }
        if (ref.startsWith("category-zone:")) {
            return "CATEGORY_ZONE";
        }
        if (ref.startsWith("warehouse:")) {
            return "WAREHOUSE";
        }
        if (ref.startsWith("folder:")) {
            return "FOLDER";
        }
        return "CHEST";
    }

    private static boolean isActive(TaskRunState state) {
        return switch (state) {
            case QUEUED, RUNNING, WAITING, INTERRUPTING, INTERRUPTION_FAILED -> true;
            default -> false;
        };
    }

    private static TaskMenuData.Command runCommand(TaskRunSnapshot run) {
        return switch (run.state()) {
            case RUNNING, QUEUED, WAITING ->
                    new TaskMenuData.Command(TaskMenuData.Action.CANCEL, run.runId(),
                            null, false, "cancel");
            case INTERRUPTION_FAILED -> run.storageToVerify().isEmpty()
                    ? new TaskMenuData.Command(TaskMenuData.Action.RETRY, run.runId(),
                            null, true, "retry") : null;
            default -> null;
        };
    }

    private static TaskMenuData.Row buildToggleRow(UUID id, String name,
            TaskMenuData.Action action, String revision, boolean enabled,
            TaskRunSnapshot run, boolean listener) {
        if (run != null && (run.state() == TaskRunState.INTERRUPTING
                || run.state() == TaskRunState.INTERRUPTION_FAILED)) {
            return new TaskMenuData.Row(name, run.state().name(),
                    run.message() == null ? "" : run.message(), run.updatedAt(),
                    runCommand(run), run.runId());
        }
        boolean start = !enabled && run == null;
        String label = listener ? (start ? "enable" : "disable") : (start ? "run" : "cancel");
        String state = enabled ? (action == TaskMenuData.Action.SCHEDULE ? "SCHEDULED"
                : "LISTENING") : listener ? "OFF" : "READY";
        return new TaskMenuData.Row(name, run == null ? state : run.state().name(),
                run == null || run.message() == null ? "" : run.message(), null,
                new TaskMenuData.Command(action, id, revision, start, label),
                run == null ? null : run.runId());
    }
}
