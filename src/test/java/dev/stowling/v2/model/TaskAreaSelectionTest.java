package dev.stowling.v2.model;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TaskAreaSelectionTest {
    private final UUID id = UUID.randomUUID();
    private final String folder = "folder:" + id;
    private final String a = "category-zone:" + UUID.randomUUID();
    private final String b = "category-zone:" + UUID.randomUUID();
    private final String region = "region:" + UUID.randomUUID();
    private final String point = "coordinate:" + UUID.randomUUID();
    private final CoordinateCatalog catalog = new CoordinateCatalog(
            List.of(new TaskFolderDefinition(id, "仓库")), List.of(),
            Map.of(a, id, b, id, region, id, point, id), List.of(b, region, point, a));
    private final TaskAreaSelection selection = new TaskAreaSelection(AppConfig.empty().withCoordinateCatalog(catalog));

    private TaskStep task(String module) {
        return TaskStep.action(UUID.randomUUID(), module, Map.of("targetRefs",
                "[\"" + folder + "\",\"" + b + "\"]"));
    }

    private List<String> targets(TaskStep step) {
        return ContainerCacheRefresh.readTargets(step.parameters()).stream().map(ResourceReference::encode).toList();
    }

    @Test void classificationUsesFolderOrderAndUpdatesMembershipWithoutEditingTask() {
        var step = task(AutoClassifyDefinition.CLASSIFICATION_MODULE);
        assertEquals(List.of(b, a), targets(selection.resolve(step)));
        var moved = new TaskAreaSelection(AppConfig.empty().withCoordinateCatalog(catalog.move(a, null)));
        assertEquals(List.of(b), targets(moved.resolve(step)));
        assertEquals(List.of(folder, b), targets(step));
    }

    @Test void refreshIncludesRegionsButSkipsPoints() {
        assertEquals(List.of(b, region, a), targets(selection.resolve(task(ContainerCacheRefresh.MODULE))));
    }

    @Test void refreshKeepsWarehouseFolderOrderAndDeduplicatesTheDirectSelection() {
        UUID saved = UUID.randomUUID();
        String warehouse = "warehouse:" + saved;
        var directory = catalog.editWarehouse(saved, "石材", List.of(region, point))
                .place(warehouse, id, region, List.of(warehouse));
        var areas = new TaskAreaSelection(AppConfig.empty().withCoordinateCatalog(directory));
        var step = TaskStep.action(UUID.randomUUID(), ContainerCacheRefresh.MODULE,
                Map.of("targetRefs", "[\"" + folder + "\",\"" + warehouse + "\"]"));
        assertEquals(List.of(b, warehouse, region, a), targets(areas.resolve(step)));
        assertEquals(List.of(folder, warehouse), targets(step));
    }

    @Test void restockFiltersTargetsAndDeduplicatesSourcesInOrder() {
        var step = TaskStep.action(UUID.randomUUID(), TaskDefinition.AUTO_CRAFT_RESTOCK, Map.of(
                "targetRefs", "[\"" + folder + "\"]", "workAreaRef", region,
                "emptyBoxSourceRef", point,
                "sources", "[{\"kind\":\"REGION\",\"ref\":\"" + region
                        + "\"},{\"kind\":\"FOLDER\",\"ref\":\"" + folder + "\"}]"));
        var resolved = selection.resolve(step);
        assertEquals(List.of(b, a), targets(resolved));
        assertEquals(List.of(region, b, a), CraftRestockConfig.from(resolved.parameters())
                .sources().stream().map(source -> source.ref().encode()).toList());
    }

    @Test void emptyFolderCannotFallBackToOtherStock() {
        var empty = new TaskAreaSelection(AppConfig.empty().withCoordinateCatalog(
                catalog.move(a, null).move(b, null).move(region, null)));
        var step = TaskStep.action(UUID.randomUUID(), MaterialRequirements.MODULE, Map.of("sourceZoneRef", folder));
        assertThrows(IllegalArgumentException.class, () -> empty.resolve(step));
    }
}
