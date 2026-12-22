package dev.stowling.v2.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.v2.config.ConfigValidator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ClassificationBaselineFlowTest {
    @Test
    void independentClassificationKeepsItsTaskIdAndOrderedZonesInOneAction() {
        var definition = definition(AutoClassifyDefinition.Kind.CLASSIFICATION);
        var task = AutoClassifyTaskFactory.tasks(definition, List.of()).stream()
                .filter(value -> value.id().equals(definition.classificationTaskId()))
                .findFirst().orElseThrow();
        assertEquals(definition.id(), task.id());
        assertTrue(AutoClassifyDefinition.isClassificationRound(task.steps()));
        var parameters = task.steps().getFirst().parameters();
        assertEquals(definition.cacheLocationRef(), parameters.get(ConfigValidator.CACHE_LOCATION_REF));
        assertEquals("false", parameters.get("sourceBoxPreprocessingEnabled"));
        assertEquals(definition.classificationAreas().stream().map(AutoClassifyAreaDefinition::categoryZoneRef).toList(),
                ContainerCacheRefresh.readTargets(parameters).stream().map(ResourceReference::encode).toList());
        for (var target : ContainerCacheRefresh.readTargets(parameters)) {
            assertTrue(TaskFlowNormalizer.references(task, target));
        }
    }

    @Test
    void sourcePreprocessingChangesOnlyTheOrderParameter() {
        var original = definition(AutoClassifyDefinition.Kind.CLASSIFICATION);
        var enabled = new AutoClassifyDefinition(original.id(), original.name(), false, false, true,
                null, null, original.cacheLocationRef(), original.classificationAreas(), TaskPriority.NORMAL,
                false, null, null, null, null, original.kind(), null, null, null, null, null, null, false, true);
        var baseline = AutoClassifyTaskFactory.tasks(original, List.of()).getFirst().steps();
        var steps = AutoClassifyTaskFactory.tasks(enabled, List.of()).getFirst().steps();
        assertEquals(1, flatten(steps).size());
        assertTrue(AutoClassifyDefinition.isClassificationRound(steps));
        var expected = new java.util.HashMap<>(baseline.getFirst().parameters());
        expected.put("sourceBoxPreprocessingEnabled", "true");
        assertEquals(expected, steps.getFirst().parameters());
    }

    @Test
    void ordinarySortingDoesNotInheritTheIndependentClassificationHandoff() {
        var source = "region:" + UUID.randomUUID();
        var zone = "category-zone:" + UUID.randomUUID();
        var ordinary = flatten(TaskFlowTemplates.sortByCategoryZone(source, zone, Map.of()));
        var classification = flatten(TaskFlowTemplates.sortByCategoryZone(
                source, zone, Map.of(), List.of(), true));
        assertEquals(1, ordinary.stream().filter(step -> ConfigValidator.SELECT_STORAGE_TARGET
                .equals(step.moduleId())).count());
        assertEquals(2, classification.stream().filter(step -> ConfigValidator.SELECT_STORAGE_TARGET
                .equals(step.moduleId())).count());
        assertTrue(ordinary.stream().filter(step -> ConfigValidator.ASSERT_NO_MANAGED_ITEMS
                        .equals(step.moduleId())).allMatch(step -> step.parameters().isEmpty()));
    }

    @Test
    void generatedRunsAreStableWhenSavedStepsAreNormalizedAgain() {
        var definition = definition(AutoClassifyDefinition.Kind.CLASSIFICATION);
        var source = ResourceReference.parse(definition.cacheLocationRef()).uuid();
        var regions = List.of(new RegionDefinition(source, "Source", 0, 64, 0, 0, 64, 0));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(),
                AutoClassifyTaskFactory.tasks(definition, List.of()), regions,
                List.of(), List.of(), List.of(), List.of(definition));
        var first = TaskFlowNormalizer.normalize(config);
        assertEquals(first, TaskFlowNormalizer.normalize(first));
        assertFalse(first.tasks().isEmpty());
    }

    private static AutoClassifyDefinition definition(AutoClassifyDefinition.Kind kind) {
        return new AutoClassifyDefinition(UUID.randomUUID(), "Sort", false, false, true,
                kind == AutoClassifyDefinition.Kind.CLASSIFICATION ? null
                        : "coordinate:" + UUID.randomUUID(),
                null, "region:" + UUID.randomUUID(),
                List.of(new AutoClassifyAreaDefinition("category-zone:" + UUID.randomUUID()),
                        new AutoClassifyAreaDefinition("category-zone:" + UUID.randomUUID())),
                TaskPriority.NORMAL, false, null, null, null, null, kind, null,
                null, null, null, null, null);
    }

    private static List<TaskStep> flatten(List<TaskStep> steps) {
        List<TaskStep> result = new ArrayList<>();
        for (TaskStep step : steps) {
            result.add(step);
            result.addAll(flatten(step.steps()));
            result.addAll(flatten(step.otherwise()));
        }
        return List.copyOf(result);
    }
}
