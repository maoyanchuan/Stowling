package dev.stowling.v2.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.google.gson.Gson;
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.config.ConfigValidator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PickupCacheTaskTest {
    @Test
    void ordinaryPickupUsesOneCycleWithARealCacheReferenceAndValidConfiguration() {
        var point = new CoordinatePoint(UUID.randomUUID(), "Pickup", 0, 64, 0);
        var cache = new CoordinatePoint(UUID.randomUUID(), "Cache", 1, 64, 0);
        var definition = definition(point, cache, null);
        var tasks = AutoClassifyTaskFactory.tasks(definition, List.of());

        assertEquals(1, tasks.getFirst().steps().size());
        var cycle = tasks.getFirst().steps().getFirst();
        assertEquals(ConfigValidator.DROPPED_ITEM_PICKUP, cycle.moduleId());
        assertFalse(definition.cachePolicy().enabled());
        assertEquals("coordinate:" + cache.id(), cycle.parameters()
                .get(ConfigValidator.CACHE_LOCATION_REF));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(point, cache), tasks,
                List.of(), List.of(), AutoClassifyTaskFactory.triggers(definition, List.of()), List.of(), List.of(definition));
        ConfigValidator.requireValid(config);
        assertEquals(config, TaskFlowNormalizer.normalize(config));
    }

    @Test
    void savedPickupFlowsMigrateWithoutLosingIdentityOrTheirPostSuccessTask(@TempDir Path directory) throws Exception {
        var point = new CoordinatePoint(UUID.randomUUID(), "Pickup", 0, 64, 0);
        var cache = new CoordinatePoint(UUID.randomUUID(), "Cache", 1, 64, 0);
        var successor = new TaskDefinition(UUID.randomUUID(), "Next", List.of(TaskStep.action(UUID.randomUUID(),
                ConfigValidator.MOVE_TO_COORDINATE, Map.of(ConfigValidator.TARGET_REF, "coordinate:" + cache.id()))));
        String next = "task:" + successor.id();
        var definition = definition(point, cache, next);
        var tasks = new ArrayList<>(AutoClassifyTaskFactory.tasks(definition, List.of()));
        TaskDefinition generated = tasks.getFirst();
        var legacy = new ArrayList<>(TaskFlowTemplates.collect("coordinate:" + point.id(),
                "coordinate:" + cache.id(), Map.of("cacheIntakeMode", "PACK_FIRST", "cacheThresholdPercent", "80",
                        "classificationTaskRef", "")));
        TaskStep followUp = TaskStep.createTask(UUID.randomUUID(), Map.of(
                ConfigValidator.TASK_REF, next,
                ConfigValidator.CREATE_AFTER_SUCCESS, "true",
                ConfigValidator.CREATE_DELAY_SECONDS, "15"));
        legacy.add(followUp);
        tasks.set(0, new TaskDefinition(generated.id(), generated.name(), generated.priority(),
                false, legacy, TaskInterruptionMode.CUSTOM, "task:" + definition.interruptionTaskId(),
                false, false, null, generated.cleanupPolicy()));
        tasks.add(successor);
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(point, cache), tasks,
                List.of(), List.of(), AutoClassifyTaskFactory.triggers(definition, List.of()), List.of(), List.of(definition));

        var json = new Gson().toJsonTree(config).getAsJsonObject();
        json.getAsJsonArray("autoClassifyTasks").get(0).getAsJsonObject()
                .getAsJsonObject("cachePolicy").addProperty("enabled", true);
        Path path = directory.resolve("legacy-pickup.json");
        Files.writeString(path, json.toString());
        AppConfig migrated = new ConfigStore(path).loadOrReset().config();
        assertFalse(migrated.autoClassifyTasks().getFirst().cachePolicy().enabled());
        TaskDefinition pickup = migrated.tasks().getFirst();

        assertEquals(generated.id(), pickup.id());
        assertEquals(legacy.getFirst().id(), pickup.steps().getFirst().id());
        assertEquals(1, pickup.steps().size());
        var round = pickup.steps().getFirst();
        assertEquals(ConfigValidator.DROPPED_ITEM_PICKUP, round.moduleId());
        assertEquals(next, round.parameters().get(ConfigValidator.TASK_REF));
        assertEquals("15", round.parameters().get(ConfigValidator.CREATE_DELAY_SECONDS));
        assertEquals(TaskInterruptionMode.NONE, pickup.interruptionMode());
        ConfigValidator.requireValid(migrated);
        assertEquals(migrated, TaskFlowNormalizer.normalize(migrated));
    }

    private static AutoClassifyDefinition definition(CoordinatePoint point, CoordinatePoint cache, String next) {
        return new AutoClassifyDefinition(UUID.randomUUID(), "Pickup", true, true, false,
                "coordinate:" + point.id(), 8, "coordinate:" + cache.id(), List.of(),
                TaskPriority.NORMAL, false, null, null, null,
                new CacheIntakePolicy(true, CacheIntakePolicy.Mode.PACK_FIRST, 80),
                AutoClassifyDefinition.Kind.PICKUP, next, 1, 15);
    }
}
