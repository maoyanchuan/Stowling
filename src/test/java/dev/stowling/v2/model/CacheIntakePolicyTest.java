package dev.stowling.v2.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.gson.Gson;
import dev.stowling.v2.config.ConfigValidator;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CacheIntakePolicyTest {
    @Test
    void oldDefinitionsDisableExperimentalPackingAndEnabledPoliciesRoundTrip() {
        var definition = new AutoClassifyDefinition(UUID.randomUUID(), "Cache", false, true, true,
                "coordinate:" + UUID.randomUUID(), 8, "region:" + UUID.randomUUID(),
                List.of(new AutoClassifyAreaDefinition("category-zone:" + UUID.randomUUID())),
                TaskPriority.NORMAL);
        assertEquals(CacheIntakePolicy.DEFAULT, definition.cachePolicy());
        var gson = new Gson();
        var json = gson.toJsonTree(definition).getAsJsonObject();
        json.remove("cachePolicy");
        assertEquals(CacheIntakePolicy.DEFAULT,
                gson.fromJson(json, AutoClassifyDefinition.class).cachePolicy());

        json.add("cachePolicy", com.google.gson.JsonParser.parseString(
                "{\"mode\":\"CLASSIFY_FIRST\",\"thresholdPercent\":65}"));
        assertFalse(gson.fromJson(json, AutoClassifyDefinition.class).cachePolicy().enabled());

        var policy = new CacheIntakePolicy(true, CacheIntakePolicy.Mode.CLASSIFY_FIRST, 65);
        json.add("cachePolicy", gson.toJsonTree(policy));
        var loaded = gson.fromJson(json, AutoClassifyDefinition.class);
        assertEquals(policy, loaded.cachePolicy());
        var intake = AutoClassifyTaskFactory.tasks(loaded, List.of()).getFirst()
                .steps().getFirst();
        assertEquals("CLASSIFY_FIRST", intake.parameters().get("cacheIntakeMode"));
        assertEquals("65", intake.parameters().get("cacheThresholdPercent"));
        assertEquals("task:" + loaded.classificationTaskId(), intake.parameters().get("classificationTaskRef"));
    }

    @Test
    void disablingPackingReplacesPersistedExperimentalStepsAndRemainsDisabledOnRestart() {
        var original = new AutoClassifyDefinition(UUID.randomUUID(), "Cache", false, true, true,
                "coordinate:" + UUID.randomUUID(), 8, "region:" + UUID.randomUUID(),
                List.of(new AutoClassifyAreaDefinition("category-zone:" + UUID.randomUUID())),
                TaskPriority.NORMAL);
        var gson = new Gson();
        var json = gson.toJsonTree(original).getAsJsonObject();
        json.add("cachePolicy", gson.toJsonTree(new CacheIntakePolicy(
                true, CacheIntakePolicy.Mode.PACK_FIRST, 65)));
        var enabled = gson.fromJson(json, AutoClassifyDefinition.class);
        var tasks = AutoClassifyTaskFactory.tasks(enabled, List.of());
        json.getAsJsonObject("cachePolicy").remove("enabled");
        var legacy = gson.fromJson(json, AutoClassifyDefinition.class);
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), tasks,
                List.of(), List.of(), List.of(), List.of(), List.of(legacy));

        var migrated = TaskFlowNormalizer.normalize(config);
        TaskStep ordinary = migrated.tasks().getFirst().steps().getFirst();
        assertEquals(ConfigValidator.COLLECT_DROPPED_ITEMS, ordinary.moduleId());
        assertFalse(ordinary.parameters().containsKey("cacheIntakeMode"));
        assertFalse(ordinary.parameters().containsKey("cacheThresholdPercent"));
        assertFalse(ordinary.parameters().containsKey("classificationTaskRef"));
        assertEquals(65, migrated.autoClassifyTasks().getFirst().cachePolicy().thresholdPercent());
        assertFalse(migrated.autoClassifyTasks().getFirst().cachePolicy().enabled());
        assertEquals(migrated, TaskFlowNormalizer.normalize(migrated));

        var reenabled = new AppConfig(config.schemaVersion(), List.of(), migrated.tasks(),
                List.of(), List.of(), List.of(), List.of(), List.of(enabled));
        assertEquals(tasks, TaskFlowNormalizer.normalize(reenabled).tasks());

        var custom = new TaskDefinition(original.id(), "Custom", List.of(tasks.getFirst().steps().getFirst()));
        var edited = new AppConfig(config.schemaVersion(), List.of(), List.of(custom),
                List.of(), List.of(), List.of(), List.of(), List.of(legacy));
        assertEquals(custom.steps(), TaskFlowNormalizer.normalize(edited).tasks().getFirst().steps());

        var expanded = new TaskDefinition(original.id(), "Old", AutoClassifyTaskFactory.legacyCollectionSteps(enabled));
        var old = new AppConfig(config.schemaVersion(), List.of(), List.of(expanded),
                List.of(), List.of(), List.of(), List.of(), List.of(legacy));
        var upgraded = TaskFlowNormalizer.normalize(old).tasks().getFirst();
        var runnable = AutoClassifyTaskFactory.runnable(upgraded, legacy, java.util.Map.of());
        assertEquals(2, runnable.steps().size());
        assertEquals(ordinary.parameters(), runnable.steps().getFirst().parameters());
        assertEquals(expanded.steps().getLast(), runnable.steps().getLast());
    }

    @Test
    void disabledClassificationKeepsOnlyTheCacheGoalAndValidatesIntakeSettings() {
        var point = new CoordinatePoint(UUID.randomUUID(), "Drops", 0, 64, 0);
        var cache = new RegionDefinition(UUID.randomUUID(), "Cache", 1, 64, 0, 2, 64, 0);
        var owner = new AutoClassifyDefinition(UUID.randomUUID(), "Pickup", false, true, false,
                "coordinate:" + point.id(), 8, "region:" + cache.id(), List.of(), TaskPriority.NORMAL,
                false, null, null, null, new CacheIntakePolicy(true, CacheIntakePolicy.Mode.PACK_FIRST, 63));
        var tasks = AutoClassifyTaskFactory.tasks(owner, List.of());
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(point), tasks,
                List.of(cache), List.of(), List.of(), List.of(), List.of(owner));
        var normalized = TaskFlowNormalizer.normalize(config);
        ConfigValidator.requireValid(normalized);
        assertEquals(config, normalized);
        assertThrows(dev.stowling.v2.config.V2ValidationException.class, () -> ConfigValidator.requireValidStep(
                tasks.get(1).steps().getFirst(), java.util.Map.of(point.id(), point), java.util.Map.of(cache.id(), cache)));
        var pickup = tasks.getFirst().steps();
        assertEquals(1, pickup.size());
        var goal = pickup.getFirst();
        assertEquals("", goal.parameters().get("classificationTaskRef"));
        var parameters = new java.util.LinkedHashMap<>(goal.parameters());
        parameters.put("cacheThresholdPercent", "101");
        assertThrows(dev.stowling.v2.config.V2ValidationException.class, () -> ConfigValidator.requireValidStep(
                TaskStep.action(goal.id(), goal.moduleId(), parameters), java.util.Map.of(point.id(), point),
                java.util.Map.of(cache.id(), cache)));
    }

    @Test
    void rejectsPercentagesOutsideTheConfiguredRange() {
        assertThrows(IllegalArgumentException.class,
                () -> new CacheIntakePolicy(CacheIntakePolicy.Mode.PACK_FIRST, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new CacheIntakePolicy(CacheIntakePolicy.Mode.PACK_FIRST, 101));
    }
}
