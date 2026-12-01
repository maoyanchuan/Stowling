package dev.stowling.v2.model;

import dev.stowling.v2.category.UnstackableCategoryRule;
import dev.stowling.v2.config.ConfigValidator;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class TaskFlowNormalizer {
    private static final String LEGACY_SORT = ConfigValidator.SORT_CACHE_ITEMS;
    private static final String LEGACY_SORT_ZONE =
            ConfigValidator.SORT_CACHE_ITEMS_BY_CATEGORY_ZONE;
    private static final String LEGACY_COLLECT_REGION =
            ConfigValidator.COLLECT_DROPPED_ITEMS_IN_REGION;
    private static final String LEGACY_REFRESH =
            ConfigValidator.REFRESH_CATEGORY_MARKER_CACHE;
    private static final String LEGACY_AUTO_EAT =
            ConfigValidator.AUTO_EAT_AT_COORDINATE;

    private TaskFlowNormalizer() {
    }

    public static AppConfig normalize(AppConfig config) {
        return normalizeTasks(migrateUnstackableLayouts(config));
    }

    private static AppConfig migrateUnstackableLayouts(AppConfig config) {
        if (config.autoClassifyTasks().stream()
                .noneMatch(definition -> definition.unstackableRegionRef() != null)) {
            return config;
        }
        List<CategoryZoneDefinition> zones = new ArrayList<>(config.categoryZones());
        Set<String> zoneNames = new HashSet<>();
        zones.forEach(zone -> zoneNames.add(ConfigValidator.normalizeName(zone.name())));
        List<AutoClassifyDefinition> definitions = new ArrayList<>();
        Map<UUID, AutoClassifyDefinition> migrated = new LinkedHashMap<>();
        for (AutoClassifyDefinition definition : config.autoClassifyTasks()) {
            String legacyRef = definition.unstackableRegionRef();
            if (legacyRef == null) {
                definitions.add(definition);
                continue;
            }
            UUID regionId = ResourceReference.parse(legacyRef).uuid();
            RegionDefinition region = config.regions().stream()
                    .filter(value -> value.id().equals(regionId)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("不可堆叠储存区不存在"));
            List<AutoClassifyAreaDefinition> areas =
                    new ArrayList<>(definition.classificationAreas());
            String zoneRef = unstackableLayoutReference(region, legacyRef, areas, zones, zoneNames);
            if (areas.stream().noneMatch(area -> area.categoryZoneRef().equals(zoneRef))) {
                areas.add(new AutoClassifyAreaDefinition(zoneRef));
            }
            var updated = new AutoClassifyDefinition(definition.id(), definition.name(),
                    definition.enabled(), definition.collectionEnabled(),
                    definition.classificationEnabled(), definition.detectionCoordinateRef(),
                    definition.pickupRadius(), definition.cacheLocationRef(), areas,
                    definition.collectionPriority(), definition.overflowEnabled(),
                    definition.cleanupPolicy(), null, definition.overflowDestinationRef(),
                    definition.cachePolicy(), definition.kind(), definition.followUpTaskRef(),
                    definition.detectionIntervalSeconds(), definition.followUpDelaySeconds(),
                    definition.followUpEnabled(), definition.remainderPolicy(),
                    definition.robotWarehouseMixedBoxes(),
                    definition.errorSkipEnabled(),
                    definition.failureCooldownEnabled(), definition.pickupFullInventoryOpenFallbackEnabled(),
                    definition.shulkerSiteRecoveryCheckEnabled());
            definitions.add(updated);
            migrated.put(updated.classificationTaskId(), updated);
        }
        List<TaskDefinition> tasks = config.tasks().stream().map(task -> {
            AutoClassifyDefinition definition = migrated.get(task.id());
            return definition == null ? task
                    : rebuildAutoClassification(task, definition, "unstackable-layout");
        }).toList();
        return new AppConfig(config.schemaVersion(), config.coordinates(), tasks, config.regions(),
                zones, config.triggers(), config.taskFolders(), definitions,
                config.coordinateCatalog());
    }

    private static String unstackableLayoutReference(RegionDefinition region, String regionRef,
            List<AutoClassifyAreaDefinition> areas, List<CategoryZoneDefinition> zones,
            Set<String> zoneNames) {
        var bounds = new AreaBounds(region.firstX(), region.firstY(), region.firstZ(),
                region.secondX(), region.secondY(), region.secondZ());
        Set<String> selected = new HashSet<>();
        areas.forEach(area -> selected.add(area.categoryZoneRef()));
        var existing = zones.stream()
                .filter(zone -> zone.bindings().stream().anyMatch(binding ->
                        UnstackableCategoryRule.ID.equals(binding.ruleId())
                                && bounds.contains(binding.storageArea())
                                && binding.storageArea().contains(bounds)))
                .filter(zone -> selected.contains(layoutReference(zone.id()))
                        || (zone.bindings().size() == 1 && zone.expansion() == null))
                .min(Comparator.comparing(zone -> !selected.contains(layoutReference(zone.id()))));
        if (existing.isPresent()) {
            return layoutReference(existing.orElseThrow().id());
        }
        UUID zoneId = UUID.nameUUIDFromBytes(("unstackable-layout:" + regionRef)
                .getBytes(StandardCharsets.UTF_8));
        if (zones.stream().noneMatch(zone -> zone.id().equals(zoneId))) {
            UUID bindingId = UUID.nameUUIDFromBytes((zoneId + ":binding")
                    .getBytes(StandardCharsets.UTF_8));
            var binding = new CategoryBindingDefinition(bindingId, bounds, bounds,
                    UnstackableCategoryRule.ID);
            zones.add(new CategoryZoneDefinition(zoneId,
                    uniqueName(region.name() + " 不可堆叠", zoneNames), List.of(binding)));
        }
        return layoutReference(zoneId);
    }

    private static String layoutReference(UUID zoneId) {
        return ResourceReference.of(ResourceType.CATEGORY_ZONE, zoneId).encode();
    }

    private static AppConfig normalizeTasks(AppConfig config) {
        Map<UUID, AutoClassifyDefinition> independentClassifications = new LinkedHashMap<>();
        Map<UUID, AutoClassifyDefinition> autoCollections = new LinkedHashMap<>();
        Map<UUID, AutoClassifyDefinition> autoClassifications = new LinkedHashMap<>();
        Map<UUID, AutoClassifyDefinition> overflowOwners = new LinkedHashMap<>();
        Map<UUID, AutoClassifyDefinition> pickups = new LinkedHashMap<>();
        for (AutoClassifyDefinition definition : config.autoClassifyTasks()) {
            if (definition.kind() == AutoClassifyDefinition.Kind.CLASSIFICATION) {
                independentClassifications.put(definition.classificationTaskId(), definition);
            }
            if (definition.kind() != AutoClassifyDefinition.Kind.PICKUP) {
                overflowOwners.put(definition.classificationTaskId(), definition);
            }
            if (definition.kind() == AutoClassifyDefinition.Kind.PICKUP
                    && !definition.cachePolicy().enabled()) {
                pickups.put(definition.id(), definition);
            }
            if (definition.kind() == AutoClassifyDefinition.Kind.COMBINED) {
                autoCollections.put(definition.id(), definition);
                autoClassifications.put(definition.classificationTaskId(), definition);
            }
        }
        Map<UUID, TaskDefinition> originalTasks = new LinkedHashMap<>();
        for (TaskDefinition task : config.tasks()) {
            originalTasks.put(task.id(), task);
        }
        List<TaskDefinition> baseTasks = config.tasks().stream()
                .map(task -> independentClassifications.containsKey(task.id())
                        ? rebuildAutoClassification(task, independentClassifications.get(task.id()),
                                "classification-mainline") : task)
                .map(task -> normalizeTask(task, autoCollections.containsKey(task.id())
                        || autoClassifications.containsKey(task.id())))
                .map(task -> upgradeAutoCollection(task, autoCollections.get(task.id())))
                .map(task -> inheritLayoutRecognition(task, autoClassifications.get(task.id())))
                .map(task -> upgradeAutoClassification(task, autoClassifications.get(task.id())))
                .map(task -> classificationOverflowBaseline(task, overflowOwners.get(task.id())))
                .map(task -> applyOwnedTaskSettings(task, config.autoClassifyTasks()))
                .map(task -> upgradePickupCycle(task, pickups.get(task.id())))
                .map(task -> pickupFollowUpDelay(task, config.autoClassifyTasks()))
                .toList();
        List<TaskDefinition> tasks = new ArrayList<>(baseTasks);
        Set<UUID> taskIds = new HashSet<>();
        Set<String> names = new HashSet<>();
        for (TaskDefinition task : tasks) {
            taskIds.add(task.id());
            names.add(ConfigValidator.normalizeName(task.name()));
        }
        Map<UUID, TaskDefinition> replacements = new LinkedHashMap<>();
        List<TaskDefinition> generated = new ArrayList<>();
        for (TaskDefinition task : baseTasks) {
            TaskDefinition original = originalTasks.get(task.id());
            String legacyRegion = original == null
                    ? null
                    : findLegacyClassificationRegion(original.steps());
            String currentRegion = findClassificationRegion(task.steps());
            String interruptionRef = task.interruptionMode()
                    == TaskInterruptionMode.CUSTOM
                    ? task.interruptionTaskRef()
                    : null;
            UUID interruptionId = generatedInterruptionId(task.id());
            boolean generatedMissing = interruptionRef != null
                    && interruptionRef.equals(
                            ResourceReference.of(
                                    ResourceType.TASK,
                                    interruptionId
                            ).encode()
                    )
                    && !taskIds.contains(interruptionId)
                    && currentRegion != null;
            boolean needsGeneratedFlow = legacyRegion != null
                    && task.interruptionMode() == TaskInterruptionMode.DEFAULT;
            if (!needsGeneratedFlow && !generatedMissing) {
                continue;
            }
            String regionRef = legacyRegion == null
                    ? currentRegion
                    : ensureRegionReference(legacyRegion);
            String reference = ResourceReference.of(
                    ResourceType.TASK,
                    interruptionId
            ).encode();
            TaskDefinition interrupted = new TaskDefinition(
                    task.id(),
                    task.name(),
                    task.priority(),
                    task.repeatWhenIdle(),
                    task.steps(),
                    TaskInterruptionMode.CUSTOM,
                    reference,
                    false,
                    task.requeueAfterInterruption(),
                    task.folderId(),
                    task.cleanupPolicy(),
                    task.autoEatOptions(),
                    task.errorSkipEnabled(),
                    task.failureCooldownEnabled()
            );
            replacements.put(task.id(), interrupted);
            if (!taskIds.contains(interruptionId)) {
                String generatedName = uniqueName(task.name() + " 收尾", names);
                List<TaskStep> flow = remapStepIds(
                        TaskFlowTemplates.interruption(regionRef),
                        interruptionId
                );
                generated.add(new TaskDefinition(
                        interruptionId,
                        generatedName,
                        TaskPriority.NORMAL,
                        false,
                        flow,
                        TaskInterruptionMode.NONE,
                        null,
                        false,
                        false,
                        task.folderId(),
                        task.cleanupPolicy(),
                        null,
                        task.errorSkipEnabled(),
                        task.failureCooldownEnabled()
                ));
                taskIds.add(interruptionId);
            }
        }
        if (replacements.isEmpty() && generated.isEmpty()) {
            return new AppConfig(
                    config.schemaVersion(),
                    config.coordinates(),
                    tasks,
                    config.regions(),
                    config.categoryZones(),
                    config.triggers(),
                    config.taskFolders(),
                    config.autoClassifyTasks(), config.coordinateCatalog()
            );
        }
        List<TaskDefinition> replaced = tasks.stream()
                .map(task -> replacements.getOrDefault(task.id(), task))
                .toList();
        List<TaskDefinition> result = new ArrayList<>(replaced);
        result.addAll(generated);
        return new AppConfig(
                config.schemaVersion(),
                config.coordinates(),
                result,
                config.regions(),
                config.categoryZones(),
                config.triggers(),
                config.taskFolders(),
                config.autoClassifyTasks(), config.coordinateCatalog()
        );
    }

    private static TaskDefinition pickupFollowUpDelay(TaskDefinition task,
            List<AutoClassifyDefinition> definitions) {
        AutoClassifyDefinition owner = definitions.stream()
                .filter(definition -> definition.kind() == AutoClassifyDefinition.Kind.PICKUP
                        && definition.id().equals(task.id()))
                .findFirst().orElse(null);
        if (owner == null || owner.followUpTaskRef() == null) return task;
        List<TaskStep> steps = task.steps().stream().map(step -> {
            if (step.kind() != TaskStepKind.CREATE_TASK
                    || !owner.followUpTaskRef().equals(
                            step.parameters().get(ConfigValidator.TASK_REF))
                    || !Boolean.parseBoolean(step.parameters()
                            .get(ConfigValidator.CREATE_AFTER_SUCCESS))) return step;
            Map<String, String> parameters = new LinkedHashMap<>(step.parameters());
            parameters.put(ConfigValidator.CREATE_DELAY_SECONDS,
                    Integer.toString(owner.followUpDelaySeconds()));
            return TaskStep.createTask(step.id(), parameters);
        }).toList();
        return new TaskDefinition(task.id(), task.name(), task.priority(), task.repeatWhenIdle(),
                steps, task.interruptionMode(), task.interruptionTaskRef(),
                task.defaultInterruptionFlow(), task.requeueAfterInterruption(), task.folderId(),
                task.cleanupPolicy(), task.autoEatOptions(), task.errorSkipEnabled(), task.failureCooldownEnabled());
    }

    private static TaskDefinition inheritLayoutRecognition(
            TaskDefinition task,
            AutoClassifyDefinition definition
    ) {
        if (definition == null || !hasTaskRecognitionOverrides(task.steps())) {
            return task;
        }
        return rebuildAutoClassification(task, definition, "layout-recognition");
    }

    private static TaskDefinition rebuildAutoClassification(TaskDefinition task,
            AutoClassifyDefinition definition, String role) {
        List<TaskStep> steps = AutoClassifyTaskFactory.tasks(definition, List.of()).stream()
                .filter(generated -> generated.id().equals(definition.classificationTaskId()))
                .findFirst().orElseThrow().steps();
        return new TaskDefinition(task.id(), task.name(), task.priority(), task.repeatWhenIdle(),
                remapStepIds(steps, definition.derivedId(role)),
                task.interruptionMode(), task.interruptionTaskRef(),
                task.defaultInterruptionFlow(), task.requeueAfterInterruption(), task.folderId(),
                task.cleanupPolicy(), task.autoEatOptions(), definition.errorSkipEnabled(), definition.failureCooldownEnabled());
    }

    private static TaskDefinition classificationOverflowBaseline(TaskDefinition task,
            AutoClassifyDefinition definition) {
        if (definition == null) return task;
        List<TaskStep> steps = new ArrayList<>();
        Map<String, UUID> existingIds = new LinkedHashMap<>();
        int insertion = -1;
        for (TaskStep step : task.steps()) {
            if (isClassificationOverflow(step)) {
                if (insertion < 0) insertion = steps.size();
                existingIds.putIfAbsent(step.moduleId(), step.id());
            } else {
                if (insertion < 0 && ConfigValidator.SYNC_PLAYER_INVENTORY.equals(step.moduleId())) {
                    insertion = steps.size();
                }
                steps.add(step);
            }
        }
        if (insertion < 0) insertion = steps.size();
        List<TaskStep> overflow = AutoClassifyTaskFactory.classificationOverflowSteps(definition)
                .stream().map(step -> TaskStep.action(existingIds.getOrDefault(step.moduleId(),
                                definition.derivedId("overflow-baseline:" + step.moduleId())),
                        step.moduleId(), step.parameters())).toList();
        steps.addAll(insertion, overflow);
        if (steps.equals(task.steps())) return task;
        return new TaskDefinition(task.id(), task.name(), task.priority(), task.repeatWhenIdle(),
                steps, task.interruptionMode(), task.interruptionTaskRef(),
                task.defaultInterruptionFlow(), task.requeueAfterInterruption(), task.folderId(),
                task.cleanupPolicy(), task.autoEatOptions(), task.errorSkipEnabled(), task.failureCooldownEnabled());
    }

    private static boolean isClassificationOverflow(TaskStep step) {
        if (ConfigValidator.ROBOT_WAREHOUSE.equals(step.moduleId())) return true;
        if (!ClassificationRemainderPolicy.MODULE.equals(step.moduleId())) return false;
        String kind = step.parameters().get(ClassificationRemainderPolicy.KIND);
        return ClassificationRemainderPolicy.OVERFLOW.equals(kind)
                || ClassificationRemainderPolicy.OVERFLOW_AND_UNCLASSIFIABLE.equals(kind);
    }

    private static boolean hasTaskRecognitionOverrides(List<TaskStep> steps) {
        return steps.stream().anyMatch(step ->
                step.parameters().containsKey(ConfigValidator.CATEGORY_RULE_ID)
                        || step.parameters().containsKey(ConfigValidator.MARKER_SOURCES)
                        || hasTaskRecognitionOverrides(step.steps())
                        || hasTaskRecognitionOverrides(step.otherwise()));
    }

    private static TaskDefinition upgradeAutoClassification(
            TaskDefinition task,
            AutoClassifyDefinition definition
    ) {
        if (definition == null || task.steps().stream().anyMatch(step ->
                ConfigValidator.SYNC_PLAYER_INVENTORY.equals(step.moduleId()))) {
            return task;
        }
        List<TaskStep> steps = new ArrayList<>(task.steps());
        UUID seed = UUID.nameUUIDFromBytes(
                (task.id() + ":global-inventory").getBytes(StandardCharsets.UTF_8)
        );
        if (definition.overflowEnabled() && steps.stream().noneMatch(step ->
                ConfigValidator.ROBOT_WAREHOUSE.equals(step.moduleId()))) {
            steps.addAll(remapStepIds(List.of(TaskFlowTemplates.overflow(
                    definition.cacheLocationRef(), definition.overflowDestinationRef(),
                    definition.robotWarehouseMixedBoxes())),
                    definition.derivedId("overflow")));
        }
        steps.addAll(remapStepIds(TaskFlowTemplates.reconcileInventory(
                definition.cacheLocationRef(), Map.of()
        ), seed));
        return new TaskDefinition(task.id(), task.name(), task.priority(), task.repeatWhenIdle(),
                steps, task.interruptionMode(), task.interruptionTaskRef(),
                task.defaultInterruptionFlow(), task.requeueAfterInterruption(), task.folderId(),
                task.cleanupPolicy(), task.autoEatOptions(), task.errorSkipEnabled(), task.failureCooldownEnabled());
    }

    private static TaskDefinition applyOwnedTaskSettings(TaskDefinition task,
            List<AutoClassifyDefinition> definitions) {
        var owner = definitions.stream().filter(definition -> definition.id().equals(task.id())
                || definition.classificationTaskId().equals(task.id())
                || definition.interruptionTaskId().equals(task.id())).findFirst().orElse(null);
        if (owner == null) return task;
        boolean allowFallback = owner.pickupFullInventoryOpenFallbackEnabled()
                && !task.id().equals(owner.classificationTaskId());
        var steps = pickupOpenFallbackSteps(task.steps(), allowFallback);
        if (steps.equals(task.steps()) && owner.cleanupPolicy().equals(task.cleanupPolicy())
                && owner.errorSkipEnabled() == task.errorSkipEnabled()
                && owner.failureCooldownEnabled() == task.failureCooldownEnabled()) return task;
        return new TaskDefinition(task.id(), task.name(), task.priority(), task.repeatWhenIdle(),
                steps, task.interruptionMode(), task.interruptionTaskRef(),
                task.defaultInterruptionFlow(), task.requeueAfterInterruption(), task.folderId(),
                owner.cleanupPolicy(), task.autoEatOptions(), owner.errorSkipEnabled(), owner.failureCooldownEnabled());
    }

    // The saved definition owns the setting, including when a config edit leaves older generated steps.
    private static List<TaskStep> pickupOpenFallbackSteps(List<TaskStep> steps, boolean enabled) {
        String key = ConfigValidator.PICKUP_FULL_INVENTORY_OPEN_FALLBACK;
        return steps.stream().map(step -> {
            Map<String, String> parameters = step.parameters();
            boolean apply = enabled && switch (step.moduleId()) {
                case ConfigValidator.COLLECT_DROPPED_ITEMS ->
                        parameters.containsKey(ConfigValidator.CACHE_LOCATION_REF);
                case ConfigValidator.DEPOSIT_ITEMS_TO_CONTAINERS ->
                        "output:container".equals(parameters.get(ConfigValidator.TARGET_REF))
                                && ("collected".equals(parameters.get(ConfigValidator.ITEM_SOURCE))
                                || "managed".equals(parameters.get(ConfigValidator.ITEM_SOURCE)));
                default -> false;
            };
            if (apply || parameters.containsKey(key)) {
                parameters = new LinkedHashMap<>(parameters);
                if (apply) parameters.put(key, "true");
                else parameters.remove(key);
            }
            return new TaskStep(step.id(), step.kind(), step.moduleId(), parameters,
                    pickupOpenFallbackSteps(step.steps(), enabled),
                    pickupOpenFallbackSteps(step.otherwise(), enabled));
        }).toList();
    }

    private static TaskDefinition upgradePickupCycle(TaskDefinition task,
            AutoClassifyDefinition definition) {
        if (definition == null) return task;
        TaskStep generated = AutoClassifyTaskFactory.tasks(definition, List.of()).getFirst()
                .steps().getFirst();
        if (!task.steps().isEmpty() && task.steps().getFirst().moduleId().equals(generated.moduleId())
                && task.steps().getFirst().parameters().equals(generated.parameters())
                && task.steps().stream().skip(1)
                        .allMatch(step -> step.kind() == TaskStepKind.CREATE_TASK)) return task;
        UUID firstId = task.steps().isEmpty() ? definition.derivedId("pickup-cycle")
                : task.steps().getFirst().id();
        List<TaskStep> steps = new ArrayList<>(List.of(TaskStep.action(firstId,
                generated.moduleId(), generated.parameters())));
        task.steps().stream().filter(step -> step.kind() == TaskStepKind.CREATE_TASK)
                .forEach(steps::add);
        return new TaskDefinition(task.id(), task.name(), task.priority(), task.repeatWhenIdle(),
                steps, task.interruptionMode(), task.interruptionTaskRef(),
                task.defaultInterruptionFlow(), task.requeueAfterInterruption(), task.folderId(),
                task.cleanupPolicy(), task.autoEatOptions(), task.errorSkipEnabled(), task.failureCooldownEnabled());
    }

    private static TaskDefinition upgradeAutoCollection(
            TaskDefinition task, AutoClassifyDefinition definition) {
        if (definition == null || task.steps().size() < 2) return task;
        List<TaskStep> steps = task.steps();
        TaskStep generatedBatch = AutoClassifyTaskFactory.tasks(definition, List.of())
                .getFirst().steps().get(1);
        TaskStep intake = generatedBatch.steps().get(1);
        List<TaskStep> upgraded = new ArrayList<>(steps);
        TaskStep second = steps.get(1);
        if (second.kind() == TaskStepKind.REPEAT && second.steps().size() >= 3
                && ConfigValidator.SCAN_CONTAINERS_IN_REGION
                        .equals(second.steps().getFirst().moduleId())) {
            if (containsCacheIntake(second.steps()) == definition.cachePolicy().enabled()) {
                return task;
            }
            List<TaskStep> body = new ArrayList<>(second.steps());
            body.set(1, remapStepIds(List.of(intake), definition.derivedId("cache-intake"))
                    .getFirst());
            upgraded.set(1, new TaskStep(second.id(), second.kind(), second.moduleId(),
                    second.parameters(), body, second.otherwise()));
        } else if (steps.size() >= 4
                && ConfigValidator.SCAN_CONTAINERS_IN_REGION.equals(second.moduleId())) {
            boolean legacyTail = ConfigValidator.ASSERT_NO_MANAGED_ITEMS
                    .equals(steps.get(3).moduleId());
            TaskStep batch = TaskFlowTemplates.collectionBatches(steps.getFirst(), second, intake);
            upgraded = new ArrayList<>(List.of(steps.getFirst()));
            upgraded.addAll(remapStepIds(List.of(batch), definition.derivedId("cache-intake")));
            if (legacyTail) {
                Map<String, String> parameters = new LinkedHashMap<>(steps.getFirst().parameters());
                parameters.putAll(second.parameters());
                upgraded.addAll(remapStepIds(TaskFlowTemplates.reconcileInventory(
                        definition.cacheLocationRef(), parameters), steps.get(3).id()));
            }
            upgraded.addAll(steps.subList(legacyTail ? 4 : 3, steps.size()));
        } else {
            return task;
        }
        return new TaskDefinition(task.id(), task.name(), task.priority(), task.repeatWhenIdle(),
                upgraded, task.interruptionMode(), task.interruptionTaskRef(),
                task.defaultInterruptionFlow(), task.requeueAfterInterruption(), task.folderId(),
                task.cleanupPolicy(), task.autoEatOptions(), task.errorSkipEnabled(), task.failureCooldownEnabled());
    }

    private static TaskDefinition normalizeTask(TaskDefinition task, boolean autoClassify) {
        List<TaskStep> steps = normalizeSteps(task.steps(), autoClassify);
        if (autoClassify) {
            steps = upgradeMarkerRefresh(steps);
        }
        return new TaskDefinition(
                task.id(),
                task.name(),
                task.priority(),
                task.repeatWhenIdle(),
                steps,
                task.interruptionMode(),
                normalizeTaskReference(task.interruptionTaskRef()),
                task.defaultInterruptionFlow(),
                task.requeueAfterInterruption(),
                task.folderId(),
                task.cleanupPolicy(),
                task.autoEatOptions(),
                task.errorSkipEnabled(),
                task.failureCooldownEnabled()
        );
    }

    private static List<TaskStep> upgradeMarkerRefresh(List<TaskStep> steps) {
        List<TaskStep> upgraded = new ArrayList<>();
        for (int index = 0; index < steps.size(); index++) {
            TaskStep step = steps.get(index);
            if (index + 2 < steps.size()
                    && isGeneratedMarkerRefresh(step, steps.get(index + 1), steps.get(index + 2))) {
                upgraded.add(TaskFlowTemplates.refreshMarkerContainers(step.id(),
                        step.parameters().get(ConfigValidator.CATEGORY_ZONE_REF)));
                index += 2;
            } else if (step.steps().isEmpty() && step.otherwise().isEmpty()) {
                upgraded.add(step);
            } else {
                upgraded.add(new TaskStep(step.id(), step.kind(), step.moduleId(),
                        step.parameters(), upgradeMarkerRefresh(step.steps()),
                        upgradeMarkerRefresh(step.otherwise())));
            }
        }
        return List.copyOf(upgraded);
    }

    private static boolean isGeneratedMarkerRefresh(TaskStep scan, TaskStep loop, TaskStep save) {
        return ConfigValidator.SCAN_CATEGORY_MARKERS.equals(scan.moduleId())
                && scan.parameters().keySet().equals(Set.of(ConfigValidator.CATEGORY_ZONE_REF))
                && ConfigValidator.SAVE_CATEGORY_MARKER_CACHE.equals(save.moduleId())
                && scan.parameters().equals(save.parameters())
                && loop.kind() == TaskStepKind.REPEAT
                && TaskCondition.HAS_MARKER_CONTAINERS.name().equals(
                        loop.parameters().get(TaskFlowTemplates.CONDITION))
                && loop.steps().stream().map(TaskStep::moduleId).toList().equals(List.of(
                        ConfigValidator.SELECT_MARKER_CONTAINER, ConfigValidator.MOVE_TO_COORDINATE,
                        ConfigValidator.READ_CONTAINER))
                && "output:marker".equals(loop.steps().get(1).parameters()
                        .get(ConfigValidator.TARGET_REF))
                && "output:marker".equals(loop.steps().get(2).parameters()
                        .get(ConfigValidator.TARGET_REF));
    }

    private static boolean containsCacheIntake(List<TaskStep> steps) {
        return steps.stream().anyMatch(step -> "MANAGE_CACHE_INTAKE".equals(step.moduleId())
                || containsCacheIntake(step.steps()) || containsCacheIntake(step.otherwise()));
    }

    private static List<TaskStep> normalizeSteps(List<TaskStep> steps, boolean autoClassify) {
        List<TaskStep> result = new ArrayList<>();
        for (TaskStep step : steps) {
            result.addAll(normalizeStep(step, autoClassify));
        }
        return List.copyOf(result);
    }

    private static List<TaskStep> normalizeStep(TaskStep step, boolean autoClassify) {
        boolean overflow = ConfigValidator.PACK_OVERFLOW.equals(step.moduleId());
        if (autoClassify && overflow && !step.parameters().containsKey(ConfigValidator.REGION_REF)) {
            return List.of();
        }
        List<TaskStep> nested = normalizeSteps(step.steps(), autoClassify);
        List<TaskStep> otherwise = normalizeSteps(step.otherwise(), autoClassify);
        Map<String, String> parameters = normalizeParameters(
                step.moduleId(),
                step.kind(),
                step.parameters()
        );
        if (parameters.containsKey("unstackableZoneRoutingEnabled")
                || parameters.containsKey("worldUseGuardEnabled")) {
            parameters = new LinkedHashMap<>(parameters);
            parameters.remove("unstackableZoneRoutingEnabled");
            parameters.remove("worldUseGuardEnabled");
        }
        if (autoClassify && overflow) {
            parameters = new LinkedHashMap<>(parameters);
            parameters.remove(ConfigValidator.TARGET_REF);
        }
        if (autoClassify && isGeneratedCollectedDepositLoop(step, nested)) {
            nested = List.of(nested.getFirst(), nested.getLast());
        }
        if (step.kind() != TaskStepKind.ACTION) {
            return List.of(new TaskStep(
                    step.id(),
                    step.kind(),
                    "",
                    parameters,
                    nested,
                    otherwise
            ));
        }
        return switch (step.moduleId()) {
            case LEGACY_AUTO_EAT -> remapStepIds(
                    TaskFlowTemplates.autoEat(
                            parameter(parameters, ConfigValidator.TARGET_REF),
                            parameter(parameters, ConfigValidator.FOOD_ITEM_ID),
                            parameters.get(ConfigValidator.FOOD_LEVEL_THRESHOLD)
                    ),
                    step.id()
            );
            case LEGACY_SORT_ZONE -> remapStepIds(
                    TaskFlowTemplates.sortByCategoryZone(
                            parameter(parameters, ConfigValidator.REGION_REF),
                            parameter(
                                    parameters,
                                    ConfigValidator.CATEGORY_ZONE_REF
                            ),
                            scanParameters(parameters)
                    ),
                    step.id()
            );
            case LEGACY_SORT -> normalizeLegacySort(step, parameters);
            case LEGACY_REFRESH -> remapStepIds(
                    TaskFlowTemplates.refreshMarkers(
                            parameter(
                                    parameters,
                                    ConfigValidator.CATEGORY_ZONE_REF
                            ),
                            parameters.get(ConfigValidator.MAX_VOLUME)
                    ),
                    step.id()
            );
            case LEGACY_COLLECT_REGION -> normalizeLegacyRegionCollect(
                    step,
                    parameters
            );
            case ConfigValidator.DEPOSIT_ITEMS_TO_CONTAINERS ->
                    normalizeDeposit(step, parameters, nested, otherwise);
            case ConfigValidator.SYNC_COLLECTED_INVENTORY -> List.of(TaskStep.action(
                    step.id(), ConfigValidator.SYNC_PLAYER_INVENTORY, parameters
            ));
            default -> List.of(new TaskStep(
                    step.id(),
                    TaskStepKind.ACTION,
                    autoClassify && overflow
                            ? ConfigValidator.ROBOT_WAREHOUSE : step.moduleId(),
                    parameters,
                    nested,
                    otherwise
            ));
        };
    }

    private static List<TaskStep> normalizeLegacyRegionCollect(
            TaskStep step,
            Map<String, String> parameters
    ) {
        String region = parameter(parameters, ConfigValidator.REGION_REF);
        Map<String, String> collect = new LinkedHashMap<>();
        copyIfPresent(parameters, collect, ConfigValidator.ITEM_FILTER);
        copyIfPresent(parameters, collect, ConfigValidator.TIMEOUT_SECONDS);
        copyIfPresent(parameters, collect, ConfigValidator.CONTAINER_TYPES);
        copyIfPresent(parameters, collect, ConfigValidator.MAX_VOLUME);
        return remapStepIds(
                TaskFlowTemplates.collect(region, region, collect),
                step.id()
        );
    }

    private static List<TaskStep> normalizeLegacySort(
            TaskStep step,
            Map<String, String> parameters
    ) {
        String zone = parameters.get(ConfigValidator.CATEGORY_ZONE_REF);
        if (zone == null || zone.isBlank()) {
            throw new IllegalArgumentException(
                    "SORT_CACHE_ITEMS requires categoryZoneRef"
            );
        }
        return remapStepIds(
                TaskFlowTemplates.sortByCategoryZone(
                        parameter(parameters, ConfigValidator.REGION_REF),
                        zone,
                        scanParameters(parameters)
                ),
                step.id()
        );
    }

    private static boolean isGeneratedCollectedDepositLoop(TaskStep step, List<TaskStep> body) {
        if (step.kind() != TaskStepKind.REPEAT || !TaskCondition.HAS_CONTAINERS.name()
                .equals(step.parameters().get(TaskFlowTemplates.CONDITION))
                || !body.stream().map(TaskStep::moduleId).toList().equals(List.of(
                        ConfigValidator.SELECT_CONTAINER, ConfigValidator.MOVE_TO_COORDINATE,
                        ConfigValidator.DEPOSIT_ITEMS_TO_CONTAINERS))) {
            return false;
        }
        String container = ResourceReference.output("container").encode();
        var deposit = body.getLast().parameters();
        return container.equals(body.get(1).parameters().get(ConfigValidator.TARGET_REF))
                && container.equals(deposit.get(ConfigValidator.TARGET_REF))
                && "collected".equals(deposit.get(ConfigValidator.ITEM_SOURCE))
                && "true".equals(deposit.get(ConfigValidator.RETRY_ON_FAILURE));
    }

    private static List<TaskStep> normalizeDeposit(
            TaskStep step,
            Map<String, String> parameters,
            List<TaskStep> nested,
            List<TaskStep> otherwise
    ) {
        Map<String, String> normalized = new LinkedHashMap<>(parameters);
        String regionRef = normalized.remove(ConfigValidator.REGION_REF);
        boolean legacySource = "collected-this-run".equals(
                normalized.get(ConfigValidator.ITEM_SOURCE)
        );
        boolean hadScanSource =
                normalized.remove(ConfigValidator.SCAN_SOURCE) != null;
        boolean hadFillMode =
                normalized.remove(ConfigValidator.FILL_MODE) != null;
        boolean legacyControl = hadScanSource || hadFillMode || legacySource;
        String targetRef = normalized.get(ConfigValidator.TARGET_REF);
        if (targetRef != null && !targetRef.isBlank()) {
            normalizeDepositSource(normalized);
            return List.of(new TaskStep(
                    step.id(),
                    TaskStepKind.ACTION,
                    ConfigValidator.DEPOSIT_ITEMS_TO_CONTAINERS,
                    normalized,
                    List.of(),
                    List.of()
            ));
        }
        boolean priorScan = legacyControl
                || normalized.isEmpty()
                || regionRef != null;
        if (!priorScan) {
            normalized.put(
                    ConfigValidator.TARGET_REF,
                    ResourceReference.output("container").encode()
            );
            normalizeDepositSource(normalized);
            return List.of(new TaskStep(
                    step.id(),
                    TaskStepKind.ACTION,
                    ConfigValidator.DEPOSIT_ITEMS_TO_CONTAINERS,
                    normalized,
                    List.of(),
                    List.of()
            ));
        }
        return remapStepIds(
                TaskFlowTemplates.depositCollected(
                        regionRef,
                        regionRef != null
                ),
                step.id()
        );
    }

    private static void normalizeDepositSource(Map<String, String> parameters) {
        String source = parameters.get(ConfigValidator.ITEM_SOURCE);
        if ("collected-this-run".equals(source)) {
            parameters.put(ConfigValidator.ITEM_SOURCE, "collected");
        }
    }

    private static Map<String, String> normalizeParameters(
            String moduleId,
            TaskStepKind kind,
            Map<String, String> original
    ) {
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : original.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (isTypedKey(key)) {
                result.put(key, normalizeTypedValue(key, value));
            } else {
                result.put(key, value);
            }
        }
        if (kind == TaskStepKind.CREATE_TASK) {
            moveAlias(result, ConfigValidator.TASK_REF, ResourceType.TASK);
            normalizeReference(result, ConfigValidator.TASK_REF, ResourceType.TASK);
            return Map.copyOf(result);
        }
        switch (moduleId) {
            case ContainerCacheRefresh.MODULE -> {
                result.remove("reuseSafeHandEnabled");
                result.remove("nearbyRouteEnabled");
            }
            case ConfigValidator.MOVE_TO_COORDINATE,
                    ConfigValidator.WITHDRAW_FOOD -> {
                moveAlias(
                        result,
                        ConfigValidator.COORDINATE_ID,
                        ConfigValidator.TARGET_REF,
                        ResourceType.COORDINATE
                );
                normalizeReference(
                        result,
                        ConfigValidator.TARGET_REF,
                        ResourceType.COORDINATE
                );
            }
            case ConfigValidator.COLLECT_DROPPED_ITEMS -> {
                moveAreaAlias(result, ConfigValidator.AREA_REFERENCE);
                moveAreaAlias(result, ConfigValidator.COORDINATE_ID);
                moveAreaAlias(result, ConfigValidator.REGION_ID);
                normalizeArea(result, ConfigValidator.AREA_REF);
            }
            case ConfigValidator.SCAN_CONTAINERS_IN_REGION -> {
                moveAlias(
                        result,
                        ConfigValidator.REGION_ID,
                        ConfigValidator.REGION_REF,
                        ResourceType.REGION
                );
                moveAlias(
                        result,
                        ConfigValidator.CACHE_REGION_ID,
                        ConfigValidator.REGION_REF,
                        ResourceType.REGION
                );
                normalizeReference(
                        result,
                        ConfigValidator.REGION_REF,
                        ResourceType.REGION
                );
            }
            case ConfigValidator.RESOLVE_CONTAINER_CATEGORIES,
                    ConfigValidator.SCAN_CATEGORY_MARKERS,
                    ConfigValidator.SAVE_CATEGORY_MARKER_CACHE -> {
                moveAlias(
                        result,
                        ConfigValidator.CATEGORY_ZONE_ID,
                        ConfigValidator.CATEGORY_ZONE_REF,
                        ResourceType.CATEGORY_ZONE
                );
                normalizeReference(
                        result,
                        ConfigValidator.CATEGORY_ZONE_REF,
                        ResourceType.CATEGORY_ZONE
                );
            }
            case LEGACY_SORT, LEGACY_SORT_ZONE -> {
                moveAlias(
                        result,
                        ConfigValidator.CACHE_REGION_ID,
                        ConfigValidator.REGION_REF,
                        ResourceType.REGION
                );
                moveAlias(
                        result,
                        ConfigValidator.CATEGORY_ZONE_ID,
                        ConfigValidator.CATEGORY_ZONE_REF,
                        ResourceType.CATEGORY_ZONE
                );
                normalizeReference(
                        result,
                        ConfigValidator.REGION_REF,
                        ResourceType.REGION
                );
                normalizeReference(
                        result,
                        ConfigValidator.CATEGORY_ZONE_REF,
                        ResourceType.CATEGORY_ZONE
                );
            }
            case LEGACY_COLLECT_REGION -> {
                moveAlias(
                        result,
                        ConfigValidator.REGION_ID,
                        ConfigValidator.REGION_REF,
                        ResourceType.REGION
                );
                normalizeReference(
                        result,
                        ConfigValidator.REGION_REF,
                        ResourceType.REGION
                );
            }
            case LEGACY_REFRESH -> {
                moveAlias(
                        result,
                        ConfigValidator.CATEGORY_ZONE_ID,
                        ConfigValidator.CATEGORY_ZONE_REF,
                        ResourceType.CATEGORY_ZONE
                );
                normalizeReference(
                        result,
                        ConfigValidator.CATEGORY_ZONE_REF,
                        ResourceType.CATEGORY_ZONE
                );
            }
            case LEGACY_AUTO_EAT -> {
                moveAlias(
                        result,
                        ConfigValidator.COORDINATE_ID,
                        ConfigValidator.TARGET_REF,
                        ResourceType.COORDINATE
                );
                normalizeReference(
                        result,
                        ConfigValidator.TARGET_REF,
                        ResourceType.COORDINATE
                );
            }
            case ConfigValidator.DEPOSIT_ITEMS_TO_CONTAINERS -> {
                moveAlias(
                        result,
                        ConfigValidator.REGION_ID,
                        ConfigValidator.REGION_REF,
                        ResourceType.REGION
                );
                moveAlias(
                        result,
                        ConfigValidator.CACHE_REGION_ID,
                        ConfigValidator.REGION_REF,
                        ResourceType.REGION
                );
                normalizeAnyReference(result, ConfigValidator.TARGET_REF);
            }
            case ConfigValidator.WITHDRAW_ITEMS ->
                    normalizeAnyReference(result, ConfigValidator.TARGET_REF);
            case ConfigValidator.READ_CONTAINER -> normalizeAnyReference(
                    result,
                    ConfigValidator.TARGET_REF
            );
            default -> {
            }
        }
        return Map.copyOf(result);
    }

    private static void moveAreaAlias(
            Map<String, String> parameters,
            String alias
    ) {
        String value = parameters.remove(alias);
        if (value == null || value.isBlank()) {
            return;
        }
        ResourceReference reference = parseReference(
                value,
                ResourceType.COORDINATE
        );
        if (reference.type() != ResourceType.COORDINATE
                && reference.type() != ResourceType.REGION) {
            throw new IllegalArgumentException("areaRef must be coordinate or region");
        }
        parameters.put(ConfigValidator.AREA_REF, reference.encode());
    }

    private static void moveAlias(
            Map<String, String> parameters,
            String alias,
            String target,
            ResourceType type
    ) {
        String value = parameters.remove(alias);
        if (value != null && !value.isBlank()) {
            parameters.put(target, parseReference(value, type).encode());
        }
    }

    private static void moveAlias(
            Map<String, String> parameters,
            String target,
            ResourceType type
    ) {
        moveAlias(parameters, target, target, type);
    }

    private static void normalizeReference(
            Map<String, String> parameters,
            String key,
            ResourceType type
    ) {
        String value = parameters.get(key);
        if (value == null || value.isBlank()) {
            return;
        }
        parameters.put(key, parseReference(value, type).encode());
    }

    private static void normalizeAnyReference(
            Map<String, String> parameters,
            String key
    ) {
        String value = parameters.get(key);
        if (value == null || value.isBlank()) {
            return;
        }
        parameters.put(key, ResourceReference.parse(value).encode());
    }

    private static void normalizeArea(
            Map<String, String> parameters,
            String key
    ) {
        String value = parameters.get(key);
        if (value == null || value.isBlank()) {
            return;
        }
        ResourceReference reference = parseReference(value, ResourceType.COORDINATE);
        if (reference.type() != ResourceType.COORDINATE
                && reference.type() != ResourceType.REGION) {
            throw new IllegalArgumentException("areaRef must be coordinate or region");
        }
        parameters.put(key, reference.encode());
    }

    private static String normalizeTypedValue(String key, String value) {
        if (value == null || value.isBlank()) {
            return value;
        }
        ResourceType type = switch (key) {
            case ConfigValidator.REGION_REF -> ResourceType.REGION;
            case ConfigValidator.CATEGORY_ZONE_REF -> ResourceType.CATEGORY_ZONE;
            case ConfigValidator.TASK_REF -> ResourceType.TASK;
            case ConfigValidator.AREA_REF, ConfigValidator.TARGET_REF -> null;
            default -> null;
        };
        if (type == null) {
            return value;
        }
        return parseReference(value, type).encode();
    }

    private static boolean isTypedKey(String key) {
        return ConfigValidator.TARGET_REF.equals(key)
                || ConfigValidator.AREA_REF.equals(key)
                || ConfigValidator.REGION_REF.equals(key)
                || ConfigValidator.CATEGORY_ZONE_REF.equals(key)
                || ConfigValidator.TASK_REF.equals(key);
    }

    private static ResourceReference parseReference(
            String value,
            ResourceType fallback
    ) {
        try {
            if (value.contains(":")) {
                return ResourceReference.parse(value);
            }
            return new ResourceReference(fallback, value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(
                    "invalid resource reference: " + value,
                    exception
            );
        }
    }

    private static String normalizeTaskReference(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return parseReference(value, ResourceType.TASK).encode();
    }

    private static Map<String, String> scanParameters(
            Map<String, String> parameters
    ) {
        Map<String, String> result = new LinkedHashMap<>();
        copyIfPresent(parameters, result, ConfigValidator.CONTAINER_TYPES);
        copyIfPresent(parameters, result, ConfigValidator.MAX_VOLUME);
        copyIfPresent(parameters, result, ConfigValidator.MARKER_SOURCES);
        return Map.copyOf(result);
    }

    private static String parameter(
            Map<String, String> parameters,
            String key
    ) {
        String value = parameters.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(key + " is required");
        }
        return value;
    }

    private static void copyIfPresent(
            Map<String, String> source,
            Map<String, String> target,
            String key
    ) {
        String value = source.get(key);
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }

    private static String findLegacyClassificationRegion(List<TaskStep> steps) {
        for (TaskStep step : steps) {
            if (ConfigValidator.SORT_CACHE_ITEMS.equals(step.moduleId())
                    || ConfigValidator.SORT_CACHE_ITEMS_BY_CATEGORY_ZONE.equals(
                            step.moduleId()
                    )) {
                String value = step.parameters().get(ConfigValidator.CACHE_REGION_ID);
                if (value == null) {
                    value = step.parameters().get(ConfigValidator.REGION_REF);
                }
                if (value != null && !value.isBlank()) {
                    return value;
                }
            }
            String nested = findLegacyClassificationRegion(step.steps());
            if (nested != null) {
                return nested;
            }
            String alternative = findLegacyClassificationRegion(step.otherwise());
            if (alternative != null) {
                return alternative;
            }
        }
        return null;
    }

    private static String findClassificationRegion(List<TaskStep> steps) {
        String lastScan = null;
        for (TaskStep step : steps) {
            if (ConfigValidator.SCAN_CONTAINERS_IN_REGION.equals(
                    step.moduleId()
            )) {
                String value = step.parameters().get(ConfigValidator.REGION_REF);
                if (value != null && !value.isBlank()) {
                    lastScan = value;
                }
            }
            if (containsCondition(step.steps(), TaskCondition.CACHE_HAS_MORE)
                    || containsCondition(
                            step.otherwise(),
                            TaskCondition.CACHE_HAS_MORE
                    )) {
                if (lastScan != null) {
                    return lastScan;
                }
            }
            String nested = findClassificationRegion(step.steps());
            if (nested != null) {
                return nested;
            }
            String alternative = findClassificationRegion(step.otherwise());
            if (alternative != null) {
                return alternative;
            }
        }
        return lastScan;
    }

    private static boolean containsCondition(
            List<TaskStep> steps,
            TaskCondition condition
    ) {
        for (TaskStep step : steps) {
            if (step.kind() == TaskStepKind.REPEAT
                    && condition.name().equals(
                            step.parameters().get(TaskFlowTemplates.CONDITION)
                    )) {
                return true;
            }
            if (containsCondition(step.steps(), condition)
                    || containsCondition(step.otherwise(), condition)) {
                return true;
            }
        }
        return false;
    }

    private static String ensureRegionReference(String value) {
        return value.contains(":")
                ? ResourceReference.parse(value).encode()
                : ResourceReference.of(
                        ResourceType.REGION,
                        UUID.fromString(value)
                ).encode();
    }

    private static UUID generatedInterruptionId(UUID taskId) {
        return UUID.nameUUIDFromBytes(
                (taskId + ":interruption").getBytes(StandardCharsets.UTF_8)
        );
    }

    private static String uniqueName(String candidate, Set<String> names) {
        String base = candidate.length() > 80
                ? candidate.substring(0, 80)
                : candidate;
        String result = base;
        int suffix = 2;
        while (names.contains(ConfigValidator.normalizeName(result))) {
            String marker = " " + suffix++;
            int prefixLength = Math.min(base.length(), 80 - marker.length());
            result = base.substring(0, prefixLength) + marker;
        }
        names.add(ConfigValidator.normalizeName(result));
        return result;
    }

    private static List<TaskStep> remapStepIds(
            List<TaskStep> steps,
            UUID seed
    ) {
        int[] index = {0};
        return remapStepIds(steps, seed, index);
    }

    private static List<TaskStep> remapStepIds(
            List<TaskStep> steps,
            UUID seed,
            int[] index
    ) {
        List<TaskStep> result = new ArrayList<>();
        for (TaskStep step : steps) {
            UUID id = UUID.nameUUIDFromBytes(
                    (seed + ":" + index[0]++)
                            .getBytes(StandardCharsets.UTF_8)
            );
            result.add(new TaskStep(
                    id,
                    step.kind(),
                    step.moduleId(),
                    step.parameters(),
                    remapStepIds(step.steps(), seed, index),
                    remapStepIds(step.otherwise(), seed, index)
            ));
        }
        return List.copyOf(result);
    }

    public static boolean references(
            TaskDefinition task,
            ResourceReference reference
    ) {
        if (reference.encode().equals(task.cleanupPolicy().destinationRef())
                || task.cleanupPolicy().emptyBoxWarehouse() != null
                        && reference.encode().equals(
                                task.cleanupPolicy().emptyBoxWarehouse().warehouseRef())
                || reference.encode().equals(task.cleanupPolicy().packingPositionRef())
                || task.cleanupPolicy().emptyBoxRefs().contains(reference.encode())) return true;
        if (reference.type() == ResourceType.TASK
                && reference.encode().equals(task.interruptionTaskRef())) {
            return true;
        }
        return references(task.steps(), reference);
    }

    private static boolean references(
            List<TaskStep> steps,
            ResourceReference reference
    ) {
        for (TaskStep step : steps) {
            if (stepReferences(step, reference)
                    || references(step.steps(), reference)
                    || references(step.otherwise(), reference)) {
                return true;
            }
        }
        return false;
    }

    private static boolean stepReferences(
            TaskStep step,
            ResourceReference reference
    ) {
        if (ContainerCacheRefresh.MODULE.equals(step.moduleId())
                && step.parameters().containsKey(ContainerCacheRefresh.TARGET_REFS)
                && ContainerCacheRefresh.readTargets(step.parameters()).contains(reference)) {
            return true;
        }
        for (Map.Entry<String, String> entry : step.parameters().entrySet()) {
            if (parameterReferences(entry.getKey(), entry.getValue(), reference)) {
                return true;
            }
        }
        return false;
    }

    private static boolean parameterReferences(
            String key,
            String value,
            ResourceReference reference
    ) {
        try {
            return switch (key) {
                case ConfigValidator.TARGET_REF, ConfigValidator.AREA_REF,
                        ConfigValidator.CACHE_LOCATION_REF, MaterialRequirements.SOURCE_ZONE_REF,
                        ConfigValidator.AREA_REFERENCE ->
                        ResourceReference.parse(value).equals(reference);
                case ConfigValidator.REGION_REF, ConfigValidator.REGION_ID,
                        ConfigValidator.CACHE_REGION_ID ->
                        reference.type() == ResourceType.REGION
                                && parseReference(value, ResourceType.REGION)
                                .equals(reference);
                case ConfigValidator.CATEGORY_ZONE_REF,
                        ConfigValidator.CATEGORY_ZONE_ID ->
                        reference.type() == ResourceType.CATEGORY_ZONE
                                && parseReference(
                                        value,
                                        ResourceType.CATEGORY_ZONE
                                ).equals(reference);
                case ConfigValidator.TASK_REF ->
                        reference.type() == ResourceType.TASK
                                && parseReference(value, ResourceType.TASK)
                                .equals(reference);
                case ConfigValidator.COORDINATE_ID ->
                        reference.type() == ResourceType.COORDINATE
                                && parseReference(
                                        value,
                                        ResourceType.COORDINATE
                                ).equals(reference);
                default -> false;
            };
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }
}
