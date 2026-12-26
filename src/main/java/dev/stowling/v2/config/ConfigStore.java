package dev.stowling.v2.config;

import dev.stowling.v2.control.SyncVersionTracker;
import dev.stowling.v2.model.TaskStorageExperiments;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import dev.stowling.v2.category.CategoryMarkerSource;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.CraftRestockResult;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.model.TaskFlowNormalizer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public final class ConfigStore {
    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create();

    private final Path path;
    private SyncVersionTracker sync;
    // Task-start scans may hold the ConfigStore monitor. Polling only needs this file stamp.
    private final Object stampLock = new Object();
    private java.nio.file.attribute.FileTime syncModified;
    private long syncSize = -1;
    private volatile long nextSyncCheck;
    private boolean externalChangeReported;

    public synchronized void trackChanges(SyncVersionTracker tracker) {
        synchronized (stampLock) {
            sync = tracker;
            updateFileStamp();
            nextSyncCheck = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(4);
        }
    }

    public void checkExternalChanges() {
        long now = System.nanoTime();
        if (now - nextSyncCheck >= 0) checkFileStamp(now);
    }

    void checkFileStamp(long now) {
        synchronized (stampLock) {
            if (now - nextSyncCheck < 0) return;
            nextSyncCheck = now + java.util.concurrent.TimeUnit.SECONDS.toNanos(4);
            if (updateFileStamp()) {
                externalChangeReported = true;
                sync.configChanged();
            }
        }
    }

    private boolean updateFileStamp() {
        java.nio.file.attribute.FileTime modified = null;
        long size = -1;
        try {
            var attrs = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class);
            modified = attrs.lastModifiedTime();
            size = attrs.size();
        } catch (IOException unavailable) {
            // Missing or inaccessible is a distinct state. Keep polling for recovery.
        }
        boolean changed = !Objects.equals(modified, syncModified) || size != syncSize;
        syncModified = modified;
        syncSize = size;
        return changed;
    }

    private byte[] validatedBytes;
    private V2ConfigSnapshot validatedSnapshot;

    public ConfigStore(Path path) {
        this.path = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
    }

    public synchronized V2ConfigSnapshot loadOrReset() {
        if (Files.notExists(path)) {
            write(AppConfig.empty());
        }
        try {
            return read();
        } catch (V2ValidationException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new V2ValidationException(
                    V2ValidationException.diagnosticMessage(exception), exception);
        }
    }

    public synchronized V2ConfigSnapshot read() {
        try {
            byte[] bytes = Files.readAllBytes(path);
            if (Arrays.equals(bytes, validatedBytes)) {
                return validatedSnapshot;
            }
            AppConfig parsed = parseConfig(
                    new String(bytes, StandardCharsets.UTF_8)
            );
            if (parsed == null) {
                throw new V2ValidationException("configuration is empty");
            }
            AppConfig config = dev.stowling.v2.control.AutoEatTask.migrateSaved(TaskFlowNormalizer.normalize(parsed));
            ConfigValidator.requireValid(config);
            validatedSnapshot = new V2ConfigSnapshot(revision(bytes), config);
            validatedBytes = bytes;
            if (sync != null) {
                synchronized (stampLock) {
                    if (updateFileStamp() || !externalChangeReported) sync.configChanged();
                    externalChangeReported = false;
                }
            }
            return validatedSnapshot;
        } catch (IOException exception) {
            throw new V2ValidationException("无法读取配置文件，请检查文件和读取权限。", exception);
        }
    }

    private static AppConfig parseConfig(String content) {
        try {
            JsonElement parsed = JsonParser.parseString(content);
            if (!parsed.isJsonObject()) {
                throw new V2ValidationException("configuration must be an object");
            }
            JsonObject root = parsed.getAsJsonObject();
            requireSchema(root);
            removeRetiredErrorSettings(root);
            requireFields(
                    root,
                    "$",
                    Set.of(
                            "schemaVersion",
                            "coordinates",
                            "tasks",
                            "regions",
                            "categoryZones",
                            "triggers",
                            "taskFolders",
                            "autoClassifyTasks", "coordinateCatalog"
                    ),
                    Set.of("schemaVersion", "coordinates", "tasks")
            );
            requireCoordinateObjects(root.get("coordinates"));
            if (root.has("regions")) {
                requireRegionObjects(root.get("regions"));
            }
            if (root.has("categoryZones")) {
                requireCategoryZoneObjects(root.get("categoryZones"));
            }
            if (root.has("triggers")) {
                requireTaskTriggerObjects(root.get("triggers"));
            }
            if (root.has("taskFolders")) {
                requireTaskFolderObjects(root.get("taskFolders"));
            }
            if (root.has("autoClassifyTasks")) {
                requireAutoClassifyObjects(root.get("autoClassifyTasks"));
            }
            JsonArray tasks = requireArray(root.get("tasks"), "tasks");
            for (int index = 0; index < tasks.size(); index++) {
                String path = "tasks[" + index + "]";
                JsonObject taskObject = requireObject(tasks.get(index), path);
                requireOptionalBoolean(taskObject, "repeatWhenIdle", path);
                removeRetiredErrorSettings(taskObject);
                removeAutoEatExperiments(taskObject);
                requireCleanupPolicy(taskObject.get("cleanupPolicy"));
                requireAutoEatOptions(taskObject.get("autoEatOptions"));
                requireFields(
                        taskObject,
                        path,
                        Set.of(
                                "id",
                                "name",
                                "priority",
                                "repeatWhenIdle",
                                "steps",
                                "trigger",
                                "interruptionMode",
                                "interruptionTaskRef",
                                "defaultInterruptionFlow",
                                "requeueAfterInterruption",
                                "folderId",
                                "cleanupPolicy", "autoEatOptions", "lastRestockResult"
                        ),
                        Set.of("id", "name", "steps")
                );
                requireStepObjects(taskObject.get("steps"), path + ".steps");
            }
            return TaskFlowNormalizer.migrateSavedInteractions(GSON.fromJson(root, AppConfig.class));
        } catch (JsonParseException exception) {
            throw new V2ValidationException(
                    V2ValidationException.diagnosticMessage(exception), exception);
        }
    }

    private static void requireOptionalBoolean(JsonObject object, String key, String path) {
        JsonElement value = object.get(key);
        if (value != null && (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())) {
            throw new V2ValidationException(path + "." + key + " 必须是布尔值");
        }
    }

    private static void removeRetiredErrorSettings(JsonObject object) {
        object.remove("errorSkipEnabled");
        object.remove("failureCooldownEnabled");
        object.remove("errorSkipCooldownEnabled");
    }

    private static void requireSchema(JsonObject root) {
        JsonElement value = root.get("schemaVersion");
        if (value == null || !value.isJsonPrimitive()) {
            throw new V2ValidationException("schemaVersion 必须是整数。");
        }
        if (!value.getAsJsonPrimitive().isNumber()) {
            throw new V2ValidationException("schemaVersion 必须是整数。");
        }
        int version;
        try {
            version = value.getAsBigDecimal().intValueExact();
        } catch (ArithmeticException | NumberFormatException exception) {
            throw new V2ValidationException("schemaVersion 必须是整数。", exception);
        }
        if (version != AppConfig.CURRENT_SCHEMA_VERSION) {
            throw new V2ValidationException("不支持 schemaVersion " + version
                    + "。请用版本 " + AppConfig.CURRENT_SCHEMA_VERSION
                    + " 重新创建配置。原配置文件已保留。");
        }
    }

    private static void requireStepObjects(JsonElement value, String path) {
        JsonArray steps = requireArray(value, path);
        for (int index = 0; index < steps.size(); index++) {
            String stepPath = path + "[" + index + "]";
            JsonObject step = requireObject(steps.get(index), stepPath);
            requireFields(
                    step,
                    stepPath,
                    Set.of(
                            "id",
                            "kind",
                            "moduleId",
                            "parameters",
                            "steps",
                            "otherwise"
                    ),
                    Set.of("id", "parameters")
            );
            JsonElement parameters = step.get("parameters");
            if (parameters.isJsonObject()) {
                parameters.getAsJsonObject().remove("pickupFullInventoryOpenFallback");
            }
            requireStringParameters(parameters, stepPath + ".parameters");
            if (new com.google.gson.JsonPrimitive(dev.stowling.v2.model.UnstackableZoneRouting.MODULE)
                    .equals(step.get("moduleId"))) {
                step.getAsJsonObject("parameters").remove("releaseUnstored");
            }
            if (step.has("steps")) {
                requireStepObjects(step.get("steps"), stepPath + ".steps");
            }
            if (step.has("otherwise")) {
                requireStepObjects(step.get("otherwise"), stepPath + ".otherwise");
            }
        }
    }

    private static void requireTaskTriggerObjects(JsonElement value) {
        for (JsonElement item : requireArray(value, "triggers")) {
            JsonObject trigger = requireObject(item, "task trigger");
            requireFields(
                    trigger,
                    "triggers",
                    Set.of(
                            "id",
                            "name",
                            "type",
                            "targetTaskId",
                            "priority",
                            "intervalTicks",
                            "cooldownTicks",
                            "coordinateId",
                            "itemFilter",
                            "foodLevelThreshold",
                            "cacheRegionId",
                            "radius",
                            "disabled",
                            "requiredProtectedFood",
                            "schedule",
                            "detectionRegionId"
                    ),
                    Set.of(
                            "id",
                            "name",
                            "type",
                            "targetTaskId",
                            "priority",
                            "intervalTicks",
                            "cooldownTicks"
                    )
            );
        }
    }

    private static void requireCleanupPolicy(JsonElement value) {
        if (value == null || value.isJsonNull()) return;
        JsonObject policy = requireObject(value, "cleanupPolicy");
        requireFields(policy, "cleanupPolicy",
                Set.of("destinationRef", "resumeMode", "emptyBoxRefs", "packingPositionRef",
                        "emptyBoxWarehouse", "storageExperiments", "yieldMode"), Set.of());
        var yieldMode = policy.get("yieldMode");
        if (yieldMode != null && !yieldMode.isJsonNull() && (!yieldMode.isJsonPrimitive()
                || !Set.of("NEVER", "STAGE", "IMMEDIATE").contains(yieldMode.getAsString()))) {
            throw new V2ValidationException("任务中断方式无效");
        }
        JsonElement experimentValue = policy.get("storageExperiments");
        if (experimentValue != null && !experimentValue.isJsonNull()) {
            var flags = requireObject(experimentValue, "storageExperiments");
            requireFields(flags, "storageExperiments", TaskStorageExperiments.FIELDS, Set.of());
            for (var field : flags.entrySet()) {
                var flag = field.getValue();
                if (!flag.isJsonPrimitive() || !flag.getAsJsonPrimitive().isBoolean()) {
                    throw new V2ValidationException("storageExperiments." + field.getKey() + " 必须是布尔值");
                }
            }
        }
        JsonElement boxValue = policy.get("emptyBoxWarehouse");
        if (boxValue != null && !boxValue.isJsonNull()) {
            var boxes = requireObject(boxValue, "emptyBoxWarehouse");
            requireFields(boxes, "emptyBoxWarehouse",
                    Set.of("enabled", "warehouseRef", "retainInCache", "cacheLimit"),
                    Set.of("enabled", "retainInCache"));
            for (String key : Set.of("enabled", "retainInCache")) {
                var flag = boxes.get(key);
                if (!flag.isJsonPrimitive() || !flag.getAsJsonPrimitive().isBoolean()) {
                    throw new V2ValidationException("emptyBoxWarehouse." + key + " 必须是布尔值");
                }
            }
            var limit = boxes.get("cacheLimit");
            if (limit != null && !limit.isJsonNull() && (!limit.isJsonPrimitive()
                    || !limit.getAsJsonPrimitive().isNumber()
                    || !limit.getAsString().matches("[0-9]+"))) {
                throw new V2ValidationException("缓存空盒保留数量必须是整数");
            }
        }
        JsonElement mode = policy.get("resumeMode");
        if (mode != null && !mode.isJsonNull() && (!mode.isJsonPrimitive()
                || !mode.getAsJsonPrimitive().isString()
                || !Set.of("RESTART", "CONTINUE").contains(mode.getAsString()))) {
            throw new V2ValidationException("cleanupPolicy.resumeMode is invalid");
        }
    }

    private static void removeAutoEatExperiments(JsonObject task) {
        if (task.has("autoEatOptions") && task.get("autoEatOptions").isJsonObject()
                && task.has("cleanupPolicy") && task.get("cleanupPolicy").isJsonObject()) {
            task.getAsJsonObject("cleanupPolicy").remove("storageExperiments");
        }
    }

    private static void requireAutoEatOptions(JsonElement value) {
        if (value == null || value.isJsonNull()) return;
        JsonObject options = requireObject(value, "autoEatOptions");
        // All retired values now use the same verified eating interaction baseline.
        options.remove("worldUseGuardEnabled");
        removeRetiredErrorSettings(options);
        options.remove("preferInventory");
        options.remove("storageExperiments");
        requireFields(options, "autoEatOptions",
                Set.of("autoRefill", "coordinateId", "refillCount", "categoryZoneId", "special",
                        "sourceRef", "stopWhenFull"),
                Set.of("autoRefill", "refillCount"));
        JsonElement source = options.get("sourceRef");
        if (source != null && !source.isJsonNull()
                && (!source.isJsonPrimitive() || !source.getAsJsonPrimitive().isString())) {
            throw new V2ValidationException("autoEatOptions.sourceRef 必须是字符串");
        }
        requireOptionalBoolean(options, "special", "autoEatOptions");
        requireOptionalBoolean(options, "stopWhenFull", "autoEatOptions");
        requireOptionalBoolean(options, "autoRefill", "autoEatOptions");
        JsonElement count = options.get("refillCount");
        try {
            if (!count.isJsonPrimitive() || !count.getAsJsonPrimitive().isNumber()) {
                throw new NumberFormatException();
            }
            count.getAsBigDecimal().intValueExact();
        } catch (ArithmeticException | NumberFormatException exception) {
            throw new V2ValidationException("autoEatOptions.refillCount 必须是整数", exception);
        }
    }

    private static void requireAutoClassifyObjects(JsonElement value) {
        Set<String> fields = Set.of(
                "id",
                "name",
                "enabled",
                "collectionEnabled",
                "classificationEnabled",
                "cacheLocationRef",
                "classificationAreas",
                "collectionPriority"
        );
        Set<String> allowed = new java.util.HashSet<>(fields);
        allowed.add("pickupRadius");
        allowed.add("detectionCoordinateRef");
        allowed.add("kind");
        allowed.add("followUpTaskRef");
        allowed.add("detectionIntervalSeconds");
        allowed.add("followUpDelaySeconds");
        allowed.add("followUpEnabled");
        allowed.add("overflowEnabled");
        allowed.add("overflowDestinationRef");
        allowed.add("cleanupPolicy");
        allowed.add("unstackableRegionRef");
        allowed.add("cachePolicy");
        allowed.add("remainderPolicy");
        allowed.add("robotWarehouseMixedBoxes");
        allowed.add("packingRecoveryStandBeforePlaceEnabled");
        allowed.add("sourceBoxPreprocessingEnabled");
        JsonArray definitions = requireArray(value, "autoClassifyTasks");
        for (int index = 0; index < definitions.size(); index++) {
            String path = "autoClassifyTasks[" + index + "]";
            JsonObject definition = requireObject(definitions.get(index), path);
            for (String retired : List.of(
                    "pickupFullInventoryOpenFallbackEnabled", "pickupCacheOpenHandReselectEnabled",
                    "standingSubregionsEnabled", "standingRangeEnabled", "shulkerRecoveryStandingRangeEnabled",
                    "shulkerSiteRecoveryCheckEnabled", "classificationOnDemandHandEnabled",
                    "tightContainerApproachEnabled", "mixedLooseRefillEnabled",
                    "foodPauseResumeEnabled", "unifiedOverflowRoutingEnabled",
                    "namedUnstackablesEnabled", "avoidEntitiesOnShulkerPlacement", "protectOnlyNamedLooseItems",
                    "unstackableZoneRoutingEnabled", "continuousContainerAccessEnabled",
                    "sameCategoryBoxBatching",
                    "classificationBaselineEnabled",
                    "classificationFullTargetHandoffEnabled",
                    "classificationPartialCacheOnDemandEnabled",
                    "classificationCachedEmptyBoxSettlementEnabled")) {
                definition.remove(retired);
            }

            removeRetiredErrorSettings(definition);
            requireFields(definition, path, allowed, fields);
            requireOptionalBoolean(definition, "packingRecoveryStandBeforePlaceEnabled", path);
            requireOptionalBoolean(definition, "sourceBoxPreprocessingEnabled", path);
            JsonElement mixedBoxes = definition.get("robotWarehouseMixedBoxes");
            if (mixedBoxes != null && (!mixedBoxes.isJsonPrimitive() || !mixedBoxes.getAsJsonPrimitive().isBoolean())) {
                throw new V2ValidationException("robotWarehouseMixedBoxes 必须是布尔值");
            }
            requireCleanupPolicy(definition.get("cleanupPolicy"));
            requireCachePolicy(definition.get("cachePolicy"));
            requireRemainderPolicy(definition.get("remainderPolicy"));
            if (new com.google.gson.JsonPrimitive("CLASSIFICATION").equals(definition.get("kind"))) {
                var policy = definition.get("remainderPolicy");
                disableEmptyOverflow(definition);
                if (policy != null && !policy.isJsonNull()) disableEmptyOverflow(policy.getAsJsonObject());
            }
            requireAutoClassifyAreas(
                    definition.get("classificationAreas"), path + ".classificationAreas");
        }
    }

    // A legacy switch alone cannot supply a destination. Leave HTTP writes strict.
    private static void disableEmptyOverflow(JsonObject settings) {
        if (!new com.google.gson.JsonPrimitive(true).equals(settings.get("overflowEnabled"))) return;
        var ref = settings.get("overflowDestinationRef");
        if (ref == null || ref.isJsonNull() || (ref.isJsonPrimitive() && ref.getAsString().isBlank())) {
            settings.addProperty("overflowEnabled", false);
        }
    }

    private static void requireAutoClassifyAreas(JsonElement value, String path) {
        JsonArray areas = requireArray(value, path);
        for (int index = 0; index < areas.size(); index++) {
            String areaPath = path + "[" + index + "]";
            JsonObject area = requireObject(areas.get(index), areaPath);
            // Gson discards the retired task policy while retaining the shared zone reference.
            requireFields(area, areaPath, Set.of(
                    "categoryZoneRef",
                    "storagePolicy"
            ), Set.of("categoryZoneRef"));
        }
    }

    private static void requireRemainderPolicy(JsonElement value) {
        if (value == null || value.isJsonNull()) return;
        var policy = requireObject(value, "remainderPolicy");
        // The verified warehouse-first order replaces both values of the retired debug switch.
        policy.remove("robotWarehouseFirstEnabled");
        requireFields(policy, "remainderPolicy", Set.of("unclassifiableEnabled",
                "unclassifiableDestinationRef", "overflowEnabled", "overflowDestinationRef",
                "overflowPackingEnabled", "overflowDestinationRefs"),
                Set.of());
        var refs = policy.get("overflowDestinationRefs");
        if (refs != null && !refs.isJsonNull()) {
            for (var ref : requireArray(refs, "remainderPolicy.overflowDestinationRefs")) {
                if (!ref.isJsonPrimitive() || !ref.getAsJsonPrimitive().isString()) {
                    throw new V2ValidationException("remainderPolicy.overflowDestinationRefs 必须是位置引用列表");
                }
            }
        }
        for (String key : List.of("unclassifiableEnabled", "overflowEnabled",
                "overflowPackingEnabled")) {
            var enabled = policy.get(key);
            if (enabled != null && (!enabled.isJsonPrimitive()
                    || !enabled.getAsJsonPrimitive().isBoolean())) {
                throw new V2ValidationException("remainderPolicy." + key + " 必须是布尔值");
            }
        }
        for (String key : List.of("unclassifiableDestinationRef", "overflowDestinationRef")) {
            var ref = policy.get(key);
            if (ref != null && !ref.isJsonNull() && (!ref.isJsonPrimitive()
                    || !ref.getAsJsonPrimitive().isString())) {
                throw new V2ValidationException("remainderPolicy." + key + " 必须是位置引用");
            }
        }
    }

    private static void requireCachePolicy(JsonElement value) {
        if (value == null || value.isJsonNull()) return;
        JsonObject policy = requireObject(value, "cachePolicy");
        requireFields(policy, "cachePolicy",
                Set.of("enabled", "mode", "thresholdPercent", "emptyBoxSourceRef", "packingMode"),
                Set.of("thresholdPercent"));
        JsonElement enabled = policy.get("enabled");
        if (enabled != null && (!enabled.isJsonPrimitive()
                || !enabled.getAsJsonPrimitive().isBoolean())) {
            throw new V2ValidationException("cachePolicy.enabled 必须是布尔值");
        }
        JsonElement mode = policy.get("mode");
        if (mode != null && !mode.isJsonNull() && (!mode.isJsonPrimitive()
                || !Set.of("PACK_FIRST", "CLASSIFY_FIRST").contains(mode.getAsString()))) {
            throw new V2ValidationException("cachePolicy.mode is invalid");
        }
        JsonElement packingMode = policy.get("packingMode");
        if (packingMode != null && !packingMode.isJsonNull() && (!packingMode.isJsonPrimitive()
                || !Set.of("SAME_ITEM", "MIXED_ITEM").contains(packingMode.getAsString()))) {
            throw new V2ValidationException("cachePolicy.packingMode 无效");
        }
        JsonElement emptyBoxRef = policy.get("emptyBoxSourceRef");
        if (emptyBoxRef != null && !emptyBoxRef.isJsonNull()
                && (!emptyBoxRef.isJsonPrimitive() || !emptyBoxRef.getAsJsonPrimitive().isString())) {
            throw new V2ValidationException("cachePolicy.emptyBoxSourceRef 必须是位置引用");
        }
        JsonElement percent = policy.get("thresholdPercent");
        if (!percent.isJsonPrimitive() || !percent.getAsJsonPrimitive().isNumber()
                || !percent.getAsString().matches("[0-9]+")) {
            throw new V2ValidationException("cachePolicy.thresholdPercent 必须是整数");
        }
    }

    private static void requireTaskFolderObjects(JsonElement value) {
        for (JsonElement item : requireArray(value, "taskFolders")) {
            requireExactFields(
                    requireObject(item, "task folder"),
                    "taskFolders",
                    Set.of("id", "name")
            );
        }
    }

    private static void requireCoordinateObjects(JsonElement value) {
        Set<String> required = Set.of("id", "name", "x", "y", "z");
        Set<String> allowed = Set.of(
                "id",
                "name",
                "x",
                "y",
                "z",
                "dimension",
                "radius"
        );
        for (JsonElement item : requireArray(value, "coordinates")) {
            JsonObject coordinate = requireObject(item, "coordinate");
            requireFields(coordinate, "coordinates", allowed, required);
        }
    }

    private static void requireRegionObjects(JsonElement value) {
        Set<String> required = Set.of(
                "id",
                "name",
                "firstX",
                "firstY",
                "firstZ",
                "secondX",
                "secondY",
                "secondZ"
        );
        var allowed = new java.util.HashSet<>(required);
        allowed.add("storageMode");
        allowed.add("storageEnabled");
        for (JsonElement item : requireArray(value, "regions")) {
            JsonObject region = requireObject(item, "region");
            requireFields(region, "regions", allowed, required);
            requireOptionalBoolean(region, "storageEnabled", "regions");
            JsonElement mode = region.get("storageMode");
            if (mode != null && (!mode.isJsonPrimitive() || !mode.getAsJsonPrimitive().isString())) {
                throw new V2ValidationException("regions.storageMode 必须是字符串");
            }
            RegionStorageMode parsed;
            try {
                parsed = mode == null ? RegionStorageMode.NORMAL : RegionStorageMode.valueOf(mode.getAsString());
            } catch (IllegalArgumentException exception) {
                throw new V2ValidationException("regions.storageMode 储存方式无效", exception);
            }
            // Migrate before Gson turns an absent primitive boolean into false.
            if (!region.has("storageEnabled")) {
                region.addProperty("storageEnabled", RegionDefinition.legacyStorageEnabled(parsed));
            }
        }
    }

    private static void requireCategoryZoneObjects(JsonElement value) {
        JsonArray zones = requireArray(value, "categoryZones");
        for (int index = 0; index < zones.size(); index++) {
            String zonePath = "categoryZones[" + index + "]";
            JsonObject zone = requireObject(zones.get(index), zonePath);
            CategoryStandingMigration.migrate(zone);
            CategoryOptionsJson.migrateLegacyPerItem(zone);
            requireFields(
                    zone,
                    zonePath,
                    Set.of("id", "name", "bindings", "expansion", "categoryOptions", "overallArea",
                            "scan", "supportBlockAssignments"),
                    Set.of("id", "name", "bindings")
            );
            JsonElement expansion = zone.get("expansion");
            var scan = zone.get("scan");
            if (scan != null && scan.isJsonObject()) {
                var legacyScan = scan.getAsJsonObject();
                legacyScan.remove("refreshMarkersWithTemplate");
                legacyScan.remove("preserveStationsOnRescan");
            }
            CategoryScanJson.validate(scan);
            SupportBlockJson.read(zone);
            if (expansion != null && !expansion.isJsonNull()) {
                JsonObject expansionObject = requireObject(
                        expansion,
                        "category expansion"
                );
                requireExactFields(
                        expansionObject,
                        zonePath + ".expansion",
                        Set.of(
                                "area",
                                "direction",
                                "step",
                                "templateCount"
                        )
                );
                requireArea(
                        expansionObject.get("area"),
                        "category expansion area"
                );
            }
            requireCategoryOptions(zone.get("categoryOptions"), zonePath + ".categoryOptions");
            JsonElement overallArea = zone.get("overallArea");
            if (overallArea != null && !overallArea.isJsonNull()) {
                requireArea(overallArea, zonePath + ".overallArea");
            }
            String bindingsPath = zonePath + ".bindings";
            JsonArray bindings = requireArray(zone.get("bindings"), bindingsPath);
            for (int bindingIndex = 0; bindingIndex < bindings.size(); bindingIndex++) {
                String bindingPath = bindingsPath + "[" + bindingIndex + "]";
                JsonObject binding = requireObject(
                        bindings.get(bindingIndex), bindingPath
                );
                requireFields(
                        binding,
                        bindingPath,
                        Set.of(
                                "id",
                                "markerArea",
                                "storageArea",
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
                        Set.of("id", "markerArea", "storageArea", "ruleId")
                );
                requireCategoryOptions(binding.get("categoryOptions"),
                        bindingPath + ".categoryOptions");
                CategoryStandingJson.validate(binding.get("standingPlan"));
                requireArea(binding.get("markerArea"), "markerArea");
                requireArea(binding.get("storageArea"), "storageArea");
                JsonElement standing = binding.get("standingArea");
                if (standing != null && !standing.isJsonNull()) {
                    requireArea(standing, "standingArea");
                }
                requireContainerOverrides(binding.get("containerOverrides"));
            }
        }
    }

    private static void requireCategoryOptions(JsonElement value, String path) {
        CategoryOptionsJson.validate(value);
    }

    private static void requireContainerOverrides(JsonElement value) {
        if (value == null || value.isJsonNull()) {
            return;
        }
        for (JsonElement item
                : requireArray(value, "containerOverrides")) {
            JsonObject override = requireObject(
                    item,
                    "container override"
            );
            requireExactFields(
                    override,
                    "containerOverrides",
                    Set.of(
                            "id",
                            "storagePosition",
                            "mode",
                            "itemIds"
                    )
            );
            requireExactFields(
                    requireObject(
                            override.get("storagePosition"),
                            "storagePosition"
                    ),
                    "storagePosition",
                    Set.of("x", "y", "z")
            );
            requireStringArray(override.get("itemIds"), "itemIds");
        }
    }

    private static void requireStringArray(
            JsonElement value,
            String name
    ) {
        for (JsonElement item : requireArray(value, name)) {
            if (!item.isJsonPrimitive()
                    || !item.getAsJsonPrimitive().isString()) {
                throw new V2ValidationException(
                        name + " must contain strings"
                );
            }
        }
    }

    private static void requireArea(JsonElement value, String name) {
        requireExactFields(
                requireObject(value, name),
                name,
                Set.of(
                        "firstX",
                        "firstY",
                        "firstZ",
                        "secondX",
                        "secondY",
                        "secondZ"
                )
        );
    }

    private static JsonArray requireArray(JsonElement value, String name) {
        if (value == null || !value.isJsonArray()) {
            throw new V2ValidationException(name + " must be an array");
        }
        return value.getAsJsonArray();
    }

    private static JsonObject requireObject(JsonElement value, String name) {
        if (value == null || !value.isJsonObject()) {
            throw new V2ValidationException(name + " must be an object");
        }
        return value.getAsJsonObject();
    }

    private static void requireExactFields(JsonObject value, String path, Set<String> fields) {
        requireFields(value, path, fields, fields);
    }

    private static void requireFields(
            JsonObject value,
            String path,
            Set<String> allowed,
            Set<String> required
    ) {
        if (!allowed.containsAll(value.keySet())) {
            var unknown = value.keySet().stream().filter(key -> !allowed.contains(key))
                    .sorted().toList();
            throw new V2ValidationException(path + " 包含不支持的字段 " + unknown);
        }
        if (!value.keySet().containsAll(required)) {
            var missing = required.stream().filter(key -> !value.has(key)).sorted().toList();
            throw new V2ValidationException(path + " 缺少必填字段 " + missing);
        }
    }

    private static void requireStringParameters(JsonElement value, String path) {
        JsonObject parameters = requireObject(value, path);
        for (var entry : parameters.entrySet()) {
            JsonElement parameter = entry.getValue();
            if (!parameter.isJsonPrimitive()
                    || !parameter.getAsJsonPrimitive().isString()) {
                throw new V2ValidationException(
                        path + "." + entry.getKey() + " must be a string"
                );
            }
        }
    }

    /** Called by the restock executor on settlement, using the current task configuration. */
    public synchronized void recordRestockResult(UUID taskId, CraftRestockResult result) {
        Objects.requireNonNull(result);
        var snapshot = read();
        var config = snapshot.config();
        var tasks = new ArrayList<>(config.tasks());
        for (int i = 0; i < tasks.size(); i++) {
            var task = tasks.get(i);
            if (task.id().equals(taskId) && task.isCraftRestock()) {
                var previous = task.lastRestockResult();
                if (previous != null && previous.finishedAtEpochMilli() > result.finishedAtEpochMilli()) return;
                tasks.set(i, task.withRestockResult(result));
                save(snapshot.revision(), new AppConfig(config.schemaVersion(), config.coordinates(),
                        tasks, config.regions(), config.categoryZones(), config.triggers(), config.taskFolders(),
                        config.autoClassifyTasks(), config.coordinateCatalog()));
                return;
            }
        }
    }

    public synchronized V2ConfigSnapshot save(
            String expectedRevision,
            AppConfig config
    ) {
        Objects.requireNonNull(expectedRevision, "expectedRevision");
        AppConfig normalized = TaskFlowNormalizer.normalize(config);
        ConfigValidator.requireValid(normalized);
        if (!read().revision().equals(expectedRevision)) {
            throw new V2RevisionConflictException();
        }
        backup();
        write(normalized);
        var saved = read();
        if (sync != null && saved.revision().equals(expectedRevision)) {
            synchronized (stampLock) {
                // An identical save replaced the file but did not change its content.
                updateFileStamp();
                externalChangeReported = false;
            }
        }
        return saved;
    }

    private void backup() {
        if (!Files.isRegularFile(path)) {
            return;
        }
        Path backup = path.resolveSibling(path.getFileName() + ".bak");
        try {
            Files.copy(path, backup, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException exception) {
            throw new V2ValidationException("configuration backup failed");
        }
    }

    private void write(AppConfig config) {
        Path parent = path.getParent();
        Path temporary = path.resolveSibling(path.getFileName() + ".tmp");
        try {
            if (parent != null) {
                Files.createDirectories(parent);
            }
            var json = GSON.toJsonTree(config).getAsJsonObject();
            json.getAsJsonArray("tasks").forEach(task -> removeAutoEatExperiments(task.getAsJsonObject()));
            Files.writeString(
                    temporary,
                    GSON.toJson(json) + System.lineSeparator(),
                    StandardCharsets.UTF_8
            );
            try {
                Files.move(
                        temporary,
                        path,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                );
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException exception) {
            throw new V2ValidationException("configuration cannot be written");
        }
    }

    private static String revision(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(content));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
