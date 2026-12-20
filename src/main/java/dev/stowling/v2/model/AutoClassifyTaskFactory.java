package dev.stowling.v2.model;

import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.AutoClassifyDefinition.Kind;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class AutoClassifyTaskFactory {
    private static final int TRIGGER_COOLDOWN_TICKS = 100;
    private static final int MAX_NAME_LENGTH = 80;

    private AutoClassifyTaskFactory() {
    }

    public static List<TaskDefinition> tasks(
            AutoClassifyDefinition definition,
            Collection<String> unavailableNames
    ) {
        Set<String> names = normalizedNames(unavailableNames);
        if (!names.add(ConfigValidator.normalizeName(definition.name()))) {
            throw new IllegalArgumentException("auto classify name is already used");
        }
        String classificationName = uniqueName(
                definition.name() + " 分类",
                names
        );
        String interruptionName = uniqueName(
                definition.name() + " 返缓存",
                names
        );
        String interruptionRef = ResourceReference.of(
                ResourceType.TASK,
                definition.interruptionTaskId()
        ).encode();
        List<TaskDefinition> result = new ArrayList<>();
        if (definition.kind() != Kind.CLASSIFICATION) {
            var steps = definition.kind() == Kind.PICKUP
                    ? List.of(pickupStep(definition, UUID.randomUUID()))
                    : collectionSteps(definition, definition.cachePolicy().enabled());
            result.add(new TaskDefinition(definition.id(), definition.name(),
                    definition.collectionPriority(), false, steps,
                    definition.kind() == Kind.PICKUP ? TaskInterruptionMode.NONE : TaskInterruptionMode.CUSTOM,
                    definition.kind() == Kind.PICKUP ? null : interruptionRef, false, false, null,
                    definition.cleanupPolicy()));
        }
        if (definition.kind() != Kind.PICKUP) {
            boolean combined = definition.kind() == Kind.COMBINED;
            result.add(new TaskDefinition(definition.classificationTaskId(),
                    combined ? classificationName : definition.name(), TaskPriority.BACKGROUND,
                    false, List.of(TaskStep.action(definition.derivedId("classification-round"),
                            AutoClassifyDefinition.CLASSIFICATION_MODULE, classificationSettings(definition))),
                    TaskInterruptionMode.CUSTOM, interruptionRef,
                    false, combined, null, definition.cleanupPolicy()));
        }
        result.add(new TaskDefinition(definition.interruptionTaskId(), interruptionName,
                TaskPriority.NORMAL, false, TaskFlowTemplates.interruption(
                        definition.cacheLocationRef()), TaskInterruptionMode.NONE, null,
                false, false, null, definition.cleanupPolicy()));
        return List.copyOf(result);
    }

    private static List<TaskStep> collectionSteps(AutoClassifyDefinition definition, boolean intakeEnabled) {
        var pickup = TaskFlowTemplates.pickupToCache(definition.detectionCoordinateRef(),
                definition.cacheLocationRef(), collectionSettings(definition, intakeEnabled));
        if (!definition.classificationEnabled()) return pickup;
        return List.of(pickup.getFirst(), createClassification(definition));
    }

    private static TaskStep createClassification(AutoClassifyDefinition definition) {
        return TaskStep.createTask(UUID.randomUUID(), Map.of(
                ConfigValidator.TASK_REF, classificationRef(definition),
                ConfigValidator.PRIORITY, TaskPriority.BACKGROUND.name()));
    }

    private static String classificationRef(AutoClassifyDefinition definition) {
        return ResourceReference.of(ResourceType.TASK, definition.classificationTaskId()).encode();
    }

    private static Map<String, String> collectionSettings(AutoClassifyDefinition definition, boolean intakeEnabled) {
        Map<String, String> collectionParameters = new LinkedHashMap<>();
        if (definition.pickupRadius() == null) {
            collectionParameters.put(ConfigValidator.DEFAULT_PICKUP_RADIUS,
                    Integer.toString(AutoClassifyDefinition.DEFAULT_PICKUP_RADIUS));
        } else {
            collectionParameters.put(ConfigValidator.PICKUP_RADIUS,
                    Integer.toString(definition.pickupRadius()));
        }
        if (intakeEnabled) {
            collectionParameters.put("cacheIntakeMode", definition.cachePolicy().mode().name());
            collectionParameters.put("cacheThresholdPercent",
                    Integer.toString(definition.cachePolicy().thresholdPercent()));
            collectionParameters.put("classificationTaskRef",
                    definition.classificationEnabled() ? classificationRef(definition) : "");
        }
        return collectionParameters;
    }

    static List<TaskStep> syncCollectionPolicy(AutoClassifyDefinition definition, List<TaskStep> steps) {
        var first = steps.getFirst();
        boolean enabled = definition.cachePolicy().enabled();
        if (first.parameters().containsKey("cacheIntakeMode") == enabled
                || !sameRecipe(steps, collectionSteps(definition, !enabled))) return steps;
        var updated = new ArrayList<>(steps);
        var pickup = collectionSteps(definition, enabled).getFirst();
        updated.set(0, TaskStep.action(first.id(), first.moduleId(), pickup.parameters()));
        return updated;
    }

    private static Map<String, String> classificationSettings(AutoClassifyDefinition definition) {
        var zones = new com.google.gson.JsonArray();
        definition.classificationAreas().forEach(area -> zones.add(area.categoryZoneRef()));
        var parameters = new LinkedHashMap<String, String>();
        parameters.put(ConfigValidator.CACHE_LOCATION_REF, definition.cacheLocationRef());
        parameters.put(ContainerCacheRefresh.TARGET_REFS, zones.toString());
        parameters.put("sourceBoxPreprocessingEnabled", Boolean.toString(definition.sourceBoxPreprocessingEnabled()));
        addFollowUp(definition, parameters);
        return parameters;
    }

    /** Old saves still carry expanded steps. Only fold generated recipes, never user-authored flows. */
    public static TaskDefinition runnable(TaskDefinition task, AutoClassifyDefinition owner,
            Map<UUID, RegionDefinition> regions) {
        if (owner == null || owner.kind() != Kind.COMBINED) return task;
        var first = task.steps().getFirst();
        List<TaskStep> goals;
        if (task.id().equals(owner.id())) {
            if (task.steps().size() < 2 || task.steps().get(1).kind() != TaskStepKind.REPEAT
                    || !sameRecipe(task.steps(), legacyCollectionSteps(owner))) return task;
            var pickup = collectionSteps(owner, owner.cachePolicy().enabled()).getFirst();
            var goal = TaskStep.action(first.id(), pickup.moduleId(), pickup.parameters());
            goals = owner.classificationEnabled() ? List.of(goal, task.steps().getLast()) : List.of(goal);
        } else if (task.id().equals(owner.classificationTaskId()) && !owner.classificationAreas().isEmpty()) {
            var params = classificationSettings(owner);
            if (AutoClassifyDefinition.isClassificationRound(task.steps())) {
                if (!first.parameters().equals(params)) return task;
            } else if (!ConfigValidator.SCAN_CONTAINERS_IN_REGION.equals(first.moduleId())
                    || !sameRecipe(task.steps(), legacyClassificationSteps(owner))) {
                return task;
            }
            var policy = owner.remainderPolicy();
            var cleanup = new TaskCleanupRouting(false,
                    policy.overflowEnabled() ? ResourceReference.parse(policy.overflowDestinationRef()) : null,
                    owner.overflowEnabled() ? ResourceReference.parse(owner.overflowDestinationRef()) : null,
                    !owner.overflowEnabled() || owner.robotWarehouseMixedBoxes());
            params.putAll(cleanup.parameters());
            params.putAll(ClassificationRouting.resolve(owner, regions).parameters());
            goals = List.of(TaskStep.action(first.id(), AutoClassifyDefinition.CLASSIFICATION_MODULE, params));
        } else return task;
        return new TaskDefinition(task.id(), task.name(), task.priority(), task.repeatWhenIdle(), goals,
                task.interruptionMode(), task.interruptionTaskRef(), task.defaultInterruptionFlow(),
                task.requeueAfterInterruption(), task.folderId(), task.cleanupPolicy(), task.autoEatOptions());
    }

    // Persisted UUIDs differ across saves. A changed operation, option or nested step is a custom flow.
    private static boolean sameRecipe(List<TaskStep> saved, List<TaskStep> generated) {
        if (saved.size() != generated.size()) return false;
        for (int i = 0; i < saved.size(); i++) {
            var a = saved.get(i);
            var b = generated.get(i);
            if (a.kind() != b.kind() || !a.moduleId().equals(b.moduleId()) || !a.parameters().equals(b.parameters())
                    || !sameRecipe(a.steps(), b.steps()) || !sameRecipe(a.otherwise(), b.otherwise())) return false;
        }
        return true;
    }

    // Only for matching and migrating expanded saves. New tasks never execute these recipes.
    static List<TaskStep> legacyCollectionSteps(AutoClassifyDefinition definition) {
        var steps = new ArrayList<>(TaskFlowTemplates.collect(definition.detectionCoordinateRef(),
                definition.cacheLocationRef(), collectionSettings(definition, definition.cachePolicy().enabled())));
        if (definition.classificationEnabled()) steps.add(createClassification(definition));
        return steps;
    }

    static List<TaskStep> legacyClassificationSteps(AutoClassifyDefinition definition) {
        List<TaskStep> classificationSteps = new ArrayList<>();
        for (AutoClassifyAreaDefinition area : definition.classificationAreas()) {
            Map<String, String> scan = new LinkedHashMap<>();
            scan.put(ConfigValidator.ALLOW_EMPTY_CONTAINER_SCAN, "true");
            List<TaskStep> preResolveSteps = List.of(TaskFlowTemplates.refreshMarkerContainers(
                    UUID.randomUUID(), area.categoryZoneRef()));
            classificationSteps.addAll(
                    TaskFlowTemplates.sortByCategoryZone(
                            definition.cacheLocationRef(),
                            area.categoryZoneRef(),
                            scan,
                            preResolveSteps,
                            false
                    )
            );
        }
        var remainders = definition.remainderPolicy();
        if (definition.kind() == Kind.COMBINED && remainders.unclassifiableEnabled()) {
            classificationSteps.add(routeRemainder(definition,
                    remainders.unclassifiableDestinationRef(),
                    ClassificationRemainderPolicy.UNCLASSIFIABLE));
        }
        classificationSteps.addAll(classificationOverflowSteps(definition));
        classificationSteps.addAll(TaskFlowTemplates.reconcileInventory(
                definition.cacheLocationRef(), Map.of(), false
        ));
        var boxWarehouse = definition.cleanupPolicy().emptyBoxWarehouse();
        if (boxWarehouse != null && boxWarehouse.enabled()) {
            classificationSteps.add(TaskStep.action(UUID.randomUUID(),
                    EmptyBoxWarehousePolicy.SETTLE_MODULE, Map.of()));
        }
        return classificationSteps;
    }

    static TaskStep pickupStep(AutoClassifyDefinition definition, UUID id) {
        var parameters = new LinkedHashMap<String, String>();
        parameters.put(ConfigValidator.AREA_REF, definition.detectionCoordinateRef());
        parameters.put(ConfigValidator.CACHE_LOCATION_REF, definition.cacheLocationRef());
        if (definition.pickupRadius() != null) {
            parameters.put(ConfigValidator.PICKUP_RADIUS, definition.pickupRadius().toString());
        }
        addFollowUp(definition, parameters);
        return TaskStep.action(id, ConfigValidator.DROPPED_ITEM_PICKUP, parameters);
    }

    private static void addFollowUp(AutoClassifyDefinition definition, Map<String, String> parameters) {
        if (definition.followUpEnabled() && definition.followUpTaskRef() != null) {
            parameters.put(ConfigValidator.TASK_REF, definition.followUpTaskRef());
            parameters.put(ConfigValidator.CREATE_DELAY_SECONDS, definition.followUpDelaySeconds().toString());
        }
    }

    static List<TaskStep> classificationOverflowSteps(AutoClassifyDefinition definition) {
        List<TaskStep> steps = new ArrayList<>();
        var remainders = definition.remainderPolicy();
        if (definition.overflowEnabled()) {
            TaskStep robot = TaskFlowTemplates.overflow(definition.cacheLocationRef(),
                    definition.overflowDestinationRef(), definition.robotWarehouseMixedBoxes());
            if (remainders.overflowEnabled()) {
                Map<String, String> parameters = new LinkedHashMap<>(robot.parameters());
                parameters.put(ClassificationRemainderPolicy.TOTAL_OVERFLOW_FOLLOWS, "true");
                robot = TaskStep.action(robot.id(), robot.moduleId(), parameters);
            }
            steps.add(robot);
        }
        if (remainders.overflowEnabled()) {
            steps.add(routeRemainder(definition, remainders.overflowDestinationRef(),
                    definition.kind() == Kind.CLASSIFICATION
                            ? ClassificationRemainderPolicy.OVERFLOW_AND_UNCLASSIFIABLE
                            : ClassificationRemainderPolicy.OVERFLOW));
        }
        return List.copyOf(steps);
    }

    private static TaskStep routeRemainder(AutoClassifyDefinition definition,
            String destination, String kind) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put(ConfigValidator.CACHE_LOCATION_REF, definition.cacheLocationRef());
        parameters.put(ConfigValidator.TARGET_REF, destination);
        parameters.put(ClassificationRemainderPolicy.KIND, kind);
        var policy = definition.remainderPolicy();
        if (kind.equals(ClassificationRemainderPolicy.OVERFLOW_AND_UNCLASSIFIABLE)
                && policy.overflowPackingEnabled()) {
            parameters.put(ClassificationRemainderPolicy.OVERFLOW_PACKING_ENABLED, "true");
        }
        return TaskStep.action(UUID.randomUUID(), ClassificationRemainderPolicy.MODULE, parameters);
    }

    public static List<TaskTriggerDefinition> triggers(
            AutoClassifyDefinition definition,
            Collection<String> unavailableNames
    ) {
        if (!definition.enabled()) {
            return List.of();
        }
        Set<String> names = normalizedNames(unavailableNames);
        List<TaskTriggerDefinition> triggers = new ArrayList<>();
        if (definition.collectionEnabled()) {
            String collectionName = uniqueName(
                    definition.name() + " 掉落监听",
                    names
            );
            ResourceReference coordinate = ResourceReference.parse(
                    definition.detectionCoordinateRef()
            );
            triggers.add(
                    new TaskTriggerDefinition(
                            definition.collectionTriggerId(),
                            collectionName,
                            TaskTriggerType.DROPPED_ITEMS,
                            definition.id(),
                            definition.collectionPriority(),
                            definition.detectionIntervalSeconds() * 20,
                            TRIGGER_COOLDOWN_TICKS,
                            coordinate.uuid(),
                            null,
                            null,
                            null,
                            definition.pickupRadius()
                    )
            );
        }
        return List.copyOf(triggers);
    }

    public static Set<UUID> ownedTaskIds(
            Collection<AutoClassifyDefinition> definitions
    ) {
        Set<UUID> ids = new LinkedHashSet<>();
        for (AutoClassifyDefinition definition : definitions) {
            ids.add(definition.id());
            if (definition.kind() == Kind.COMBINED) ids.add(definition.classificationTaskId());
            ids.add(definition.interruptionTaskId());
        }
        return Set.copyOf(ids);
    }

    public static Set<UUID> ownedTriggerIds(
            Collection<AutoClassifyDefinition> definitions
    ) {
        Set<UUID> ids = new LinkedHashSet<>();
        for (AutoClassifyDefinition definition : definitions) {
            ids.add(definition.collectionTriggerId());
            ids.add(definition.classificationTriggerId());
        }
        return Set.copyOf(ids);
    }

    public static String uniqueName(
            String candidate,
            Collection<String> names
    ) {
        return uniqueName(candidate, normalizedNames(names));
    }

    private static String uniqueName(String candidate, Set<String> names) {
        String base = candidate.length() > MAX_NAME_LENGTH
                ? candidate.substring(0, MAX_NAME_LENGTH)
                : candidate;
        String result = base;
        int suffix = 2;
        while (names.contains(ConfigValidator.normalizeName(result))) {
            String marker = " " + suffix++;
            int prefixLength = Math.min(
                    base.length(),
                    MAX_NAME_LENGTH - marker.length()
            );
            result = base.substring(0, prefixLength) + marker;
        }
        names.add(ConfigValidator.normalizeName(result));
        return result;
    }

    private static Set<String> normalizedNames(Collection<String> names) {
        Set<String> result = new LinkedHashSet<>();
        for (String name : names) {
            result.add(ConfigValidator.normalizeName(name));
        }
        return result;
    }
}
