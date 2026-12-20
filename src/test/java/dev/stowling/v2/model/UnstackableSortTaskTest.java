package dev.stowling.v2.model;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.v2.category.UnstackableCategoryRule;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.config.V2ValidationException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class UnstackableSortTaskTest {
    private final RegionDefinition cache = region("Cache", 0);
    private final RegionDefinition storage = region("Unstackable", 10);

    @Test
    void compactTaskBindsOneClassificationGoalToTheCurrentStorageBounds() {
        var task = task(sort(reference(cache), reference(storage)));
        assertEquals(task, TaskInteractionCompiler.compile(task, List.of()));
        var zones = new LinkedHashMap<UUID, CategoryZoneDefinition>();
        var compiled = TaskInteractionCompiler.compileForRun(task, List.of(),
                Map.of(cache.id(), cache, storage.id(), storage), zones);

        assertEquals(task.id(), compiled.id());
        assertTrue(AutoClassifyDefinition.isClassificationRound(compiled.steps()));
        var goal = compiled.steps().getFirst();
        assertEquals(task.steps().getFirst().id(), goal.id());
        assertEquals(reference(cache), goal.parameters().get(ConfigValidator.CACHE_LOCATION_REF));
        var targets = ContainerCacheRefresh.readTargets(goal.parameters());
        assertEquals(1, targets.size());
        assertEquals(ResourceType.CATEGORY_ZONE, targets.getFirst().type());
        assertEquals(1, zones.size());
        var binding = zones.get(targets.getFirst().uuid()).bindings().getFirst();
        assertEquals(UnstackableCategoryRule.ID, binding.ruleId());
        assertEquals(new AreaBounds(10, 64, 0, 11, 65, 1), binding.storageArea());
        assertEquals(binding.storageArea(), binding.markerArea());
        ConfigValidator.requireValidStep(goal, Map.of(), Map.of(cache.id(), cache), zones);
    }

    @Test
    void compilesSortInsideBothConditionalBranches() {
        var conditional = TaskStep.conditional(UUID.randomUUID(), Map.of("condition", "ALWAYS"),
                List.of(sort(reference(cache), reference(storage))),
                List.of(sort(reference(storage), reference(cache))));
        var zones = new LinkedHashMap<UUID, CategoryZoneDefinition>();
        var compiled = TaskInteractionCompiler.compileForRun(task(conditional), List.of(),
                Map.of(cache.id(), cache, storage.id(), storage), zones).steps().getFirst();
        assertEquals(conditional.id(), compiled.id());
        assertTrue(AutoClassifyDefinition.isClassificationRound(compiled.steps()));
        assertTrue(AutoClassifyDefinition.isClassificationRound(compiled.otherwise()));
        assertEquals(reference(cache), compiled.steps().getFirst().parameters().get(ConfigValidator.CACHE_LOCATION_REF));
        assertEquals(reference(storage), compiled.otherwise().getFirst().parameters().get(ConfigValidator.CACHE_LOCATION_REF));
        assertEquals(2, zones.size());
    }

    @Test
    void savesStandaloneTaskWithoutCoordinatesOrCategoryMarkers() {
        AppConfig config = config(sort(reference(cache), reference(storage)));

        assertDoesNotThrow(() -> ConfigValidator.requireValid(config));
        AppConfig normalized = TaskFlowNormalizer.normalize(config);
        assertEquals(config.tasks().getFirst().steps(), normalized.tasks().getFirst().steps());
        assertDoesNotThrow(() -> ConfigValidator.requireValid(normalized));
    }

    @Test
    void rejectsMissingRegionsWrongReferenceTypesAndTheSameRegion() {
        for (TaskStep invalid : List.of(
                sort(reference(cache), reference(cache)),
                sort(reference(cache), "region:" + UUID.randomUUID()),
                sort(reference(cache), "coordinate:" + UUID.randomUUID()),
                TaskStep.action(UUID.randomUUID(), ConfigValidator.SORT_UNSTACKABLE_ITEMS,
                        Map.of(ConfigValidator.REGION_REF, reference(cache))),
                TaskStep.action(UUID.randomUUID(), ConfigValidator.SORT_UNSTACKABLE_ITEMS,
                        Map.of(ConfigValidator.REGION_REF, reference(cache),
                                ConfigValidator.TARGET_REF, reference(storage), "itemFilter", "*"))
        )) {
            assertThrows(V2ValidationException.class,
                    () -> ConfigValidator.requireValid(config(invalid)));
        }
        assertThrows(IllegalArgumentException.class, () -> TaskInteractionCompiler.compile(
                task(sort(reference(cache), reference(cache))), List.of()));
        assertThrows(IllegalArgumentException.class, () -> TaskInteractionCompiler.compile(
                task(sort(reference(cache), "output:container")), List.of()));
        var valid = task(sort(reference(cache), reference(storage)));
        for (var missing : List.of(cache, storage)) {
            assertThrows(IllegalArgumentException.class, () -> TaskInteractionCompiler.compileForRun(
                    valid, List.of(), Map.of(missing.id(), missing), new LinkedHashMap<>()));
        }
    }

    private AppConfig config(TaskStep step) {
        return new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(task(step)),
                List.of(cache, storage), List.of());
    }

    private static TaskDefinition task(TaskStep step) {
        return new TaskDefinition(UUID.randomUUID(), "不可堆叠分类", List.of(step));
    }

    private static TaskStep sort(String source, String target) {
        return TaskStep.action(UUID.randomUUID(), ConfigValidator.SORT_UNSTACKABLE_ITEMS,
                Map.of(ConfigValidator.REGION_REF, source, ConfigValidator.TARGET_REF, target));
    }

    private static String reference(RegionDefinition region) {
        return ResourceReference.of(ResourceType.REGION, region.id()).encode();
    }

    private static RegionDefinition region(String name, int x) {
        return new RegionDefinition(UUID.randomUUID(), name, x, 64, 0, x + 1, 65, 1);
    }
}
