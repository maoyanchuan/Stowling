package dev.stowling.v2.control;

import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.AutoEatOptions;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskFlowTemplates;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.model.TaskStepKind;
import dev.stowling.v2.model.TaskTriggerDefinition;
import dev.stowling.v2.model.TaskTriggerType;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public record AutoEatTask(UUID id, Settings settings) {
    public record Settings(String name, String foodItemId, UUID coordinateId,
            int foodLevelThreshold, int intervalSeconds, boolean enabled,
            TaskPriority priority, boolean autoRefill, int refillCount, UUID categoryZoneId,
            Boolean special, String sourceRef, Boolean stopWhenFull) {
        public Settings(String name, String foodItemId, UUID coordinateId,
                int foodLevelThreshold, int intervalSeconds, boolean enabled,
                TaskPriority priority, boolean autoRefill, int refillCount, UUID categoryZoneId,
                Boolean special, String sourceRef) {
            this(name, foodItemId, coordinateId, foodLevelThreshold, intervalSeconds, enabled,
                    priority, autoRefill, refillCount, categoryZoneId, special, sourceRef, true);
        }

        public Settings(String name, String foodItemId, UUID coordinateId,
                int foodLevelThreshold, int intervalSeconds, boolean enabled,
                TaskPriority priority, boolean autoRefill, int refillCount, UUID categoryZoneId,
                Boolean special) {
            this(name, foodItemId, coordinateId, foodLevelThreshold, intervalSeconds, enabled,
                    priority, autoRefill, refillCount, categoryZoneId, special, null, true);
        }

        public Settings(String name, String foodItemId, UUID coordinateId,
                int foodLevelThreshold, int intervalSeconds, boolean enabled,
                TaskPriority priority, boolean autoRefill, int refillCount, UUID categoryZoneId) {
            this(name, foodItemId, coordinateId, foodLevelThreshold, intervalSeconds, enabled,
                    priority, autoRefill, refillCount, categoryZoneId, true, null, true);
        }

        public Settings(String name, String foodItemId, UUID coordinateId,
                int foodLevelThreshold, int intervalSeconds, boolean enabled,
                TaskPriority priority, boolean autoRefill, int refillCount) {
            this(name, foodItemId, coordinateId, foodLevelThreshold, intervalSeconds, enabled,
                    priority, autoRefill, refillCount, null, true, null, true);
        }

        public Settings(String name, String foodItemId, UUID coordinateId,
                int foodLevelThreshold, int intervalSeconds, boolean enabled) {
            this(name, foodItemId, coordinateId, foodLevelThreshold, intervalSeconds, enabled,
                    TaskPriority.URGENT, coordinateId != null,
                    AutoEatOptions.DEFAULT_REFILL_COUNT);
        }

        public Settings {
            foodItemId = Objects.requireNonNull(foodItemId, "foodItemId").trim();
            priority = priority == null ? TaskPriority.URGENT : priority;
            var options = new AutoEatOptions(autoRefill, coordinateId, refillCount,
                    categoryZoneId, special, sourceRef, stopWhenFull);
            coordinateId = options.coordinateId();
            categoryZoneId = options.categoryZoneId();
            special = options.special();
            sourceRef = options.sourceRef();
            stopWhenFull = options.stopWhenFull();
            if (foodLevelThreshold < 0 || foodLevelThreshold >= 20) {
                throw new IllegalArgumentException("饱食度阈值必须在 0 到 19 之间");
            }
            if (intervalSeconds < 1
                    || intervalSeconds > TaskTriggerDefinition.MAX_INTERVAL_TICKS / 20) {
                throw new IllegalArgumentException("检查间隔必须在 1 到 60 秒之间");
            }
        }

        TaskDefinition task(UUID id, String taskName) {
            return new TaskDefinition(id, taskName, priority, false,
                    TaskFlowTemplates.scheduledEating(autoRefill ? sourceRef : null, foodItemId,
                            foodLevelThreshold, refillCount),
                    null, null, false, false, null,
                    null,
                    new AutoEatOptions(autoRefill, coordinateId, refillCount, categoryZoneId,
                            special, sourceRef, stopWhenFull));
        }

        TaskTriggerDefinition trigger(TaskDefinition task, boolean listening) {
            int ticks = intervalSeconds * 20;
            return new TaskTriggerDefinition(listenerId(task.id()), task.name(),
                    TaskTriggerType.FOOD_LEVEL_AT_OR_BELOW, task.id(), task.priority(), ticks,
                    ticks, null, null,
                    foodLevelThreshold, null, null, listening ? null : true,
                    null);
        }
    }

    static UUID listenerId(UUID taskId) {
        return UUID.nameUUIDFromBytes(("auto-eat:" + taskId).getBytes(StandardCharsets.UTF_8));
    }

    static AutoEatTask from(TaskDefinition task, TaskTriggerDefinition trigger) {
        if (trigger.type() != TaskTriggerType.FOOD_LEVEL_AT_OR_BELOW
                || !task.id().equals(trigger.targetTaskId())
                || !trigger.id().equals(listenerId(task.id()))
                || trigger.foodLevelThreshold() >= 20 || trigger.intervalTicks() % 20 != 0) {
            return null;
        }
        if (task.steps().isEmpty()) {
            return null;
        }
        TaskStep hunger = task.steps().getFirst();
        if (ConfigValidator.AUTO_EAT.equals(hunger.moduleId())) {
            var options = task.autoEatOptions();
            String ref = hunger.parameters().get(ConfigValidator.TARGET_REF);
            return new AutoEatTask(task.id(), new Settings(task.name(),
                    hunger.parameters().get(ConfigValidator.FOOD_ITEM_ID), null,
                    trigger.foodLevelThreshold(), trigger.intervalTicks() / 20, trigger.enabled(),
                    task.priority(), options == null ? ref != null : options.autoRefill(),
                    options == null ? AutoEatOptions.DEFAULT_REFILL_COUNT : options.refillCount(),
                    null, options == null || options.special(),
                    options == null ? ref : options.sourceRef(),
                    options == null || options.stopWhenFull()));
        }
        if (hunger.kind() != TaskStepKind.IF || hunger.steps().isEmpty()) {
            return null;
        }
        TaskStep meals = hunger.steps().getLast();
        if (meals.kind() != TaskStepKind.REPEAT || meals.steps().isEmpty()) {
            return null;
        }
        TaskStep eat = meals.steps().getLast();
        if (!ConfigValidator.EAT_FOOD.equals(eat.moduleId())) {
            return null;
        }
        AutoEatOptions options = task.autoEatOptions();
        if (options != null) {
            return new AutoEatTask(task.id(), new Settings(task.name(),
                    eat.parameters().get(ConfigValidator.FOOD_ITEM_ID), options.coordinateId(),
                    trigger.foodLevelThreshold(), trigger.intervalTicks() / 20, trigger.enabled(),
                    task.priority(), options.autoRefill(), options.refillCount(),
                    options.categoryZoneId(), options.special(), options.sourceRef(),
                    options.stopWhenFull()));
        }
        UUID coordinate = null;
        if (meals.steps().size() == 2) {
            TaskStep refill = meals.steps().getFirst();
            TaskStep withdraw = refill.kind() == TaskStepKind.IF && !refill.steps().isEmpty()
                    ? refill.steps().getLast() : refill;
            String reference = withdraw.parameters().get(ConfigValidator.TARGET_REF);
            if (reference == null) {
                return null;
            }
            var parsed = ResourceReference.parse(reference);
            if (parsed.type() != ResourceType.COORDINATE) {
                return null;
            }
            coordinate = parsed.uuid();
        }
        return new AutoEatTask(task.id(), new Settings(task.name(),
                eat.parameters().get(ConfigValidator.FOOD_ITEM_ID), coordinate,
                trigger.foodLevelThreshold(), trigger.intervalTicks() / 20, trigger.enabled(),
                task.priority(), coordinate != null, AutoEatOptions.DEFAULT_REFILL_COUNT));
    }

    /** Restore saved refill selections. Only migrate legacy flows paired with their own listener. */
    public static AppConfig migrateSaved(AppConfig config) {
        var triggers = new ArrayList<>(config.triggers());
        var indices = new HashMap<UUID, Integer>();
        for (int i = 0; i < triggers.size(); i++) indices.put(triggers.get(i).id(), i);
        var tasks = new ArrayList<>(config.tasks());
        for (int i = 0; i < tasks.size(); i++) {
            var task = tasks.get(i);
            var options = task.autoEatOptions();
            var first = task.steps().getFirst();
            if (AutoEatOptions.isRound(task.steps()) && options != null && options.autoRefill()
                    && (!first.parameters().containsKey(ConfigValidator.TARGET_REF)
                            || !first.parameters().containsKey(ConfigValidator.REFILL_COUNT))) {
                var parameters = new HashMap<>(first.parameters());
                parameters.putIfAbsent(ConfigValidator.TARGET_REF, options.sourceRef());
                parameters.putIfAbsent(ConfigValidator.REFILL_COUNT, Integer.toString(options.refillCount()));
                tasks.set(i, new TaskDefinition(task.id(), task.name(), task.priority(), task.repeatWhenIdle(),
                        List.of(TaskStep.action(first.id(), first.moduleId(), parameters)),
                        task.interruptionMode(), task.interruptionTaskRef(), task.defaultInterruptionFlow(),
                        task.requeueAfterInterruption(), task.folderId(), task.cleanupPolicy(), options));
                continue;
            }
            var index = indices.get(listenerId(task.id()));
            if (index == null || ConfigValidator.AUTO_EAT.equals(first.moduleId())) continue;
            var meal = from(task, triggers.get(index));
            if (meal == null) continue;
            var settings = meal.settings();
            var replacement = settings.task(task.id(), task.name());
            var step = replacement.steps().getFirst();
            tasks.set(i, new TaskDefinition(task.id(), task.name(), task.priority(), task.repeatWhenIdle(),
                    List.of(TaskStep.action(task.steps().getFirst().id(), step.moduleId(), step.parameters())),
                    task.interruptionMode(), task.interruptionTaskRef(), task.defaultInterruptionFlow(),
                    task.requeueAfterInterruption(), task.folderId(), null, replacement.autoEatOptions()));
            triggers.set(index, settings.trigger(task, settings.enabled()));
        }
        return new AppConfig(config.schemaVersion(), config.coordinates(), tasks, config.regions(),
                config.categoryZones(), triggers, config.taskFolders(), config.autoClassifyTasks(),
                config.coordinateCatalog());
    }
}
