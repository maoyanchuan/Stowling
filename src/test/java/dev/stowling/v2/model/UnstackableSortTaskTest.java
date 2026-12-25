package dev.stowling.v2.model;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.config.V2ValidationException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class UnstackableSortTaskTest {
    private final RegionDefinition cache = region("Cache", 0);
    private final RegionDefinition storage = region("Unstackable", 10);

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
