package dev.stowling.v2.scan;

import static dev.stowling.v2.scan.SupportBlockSelectionTest.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.CategoryZoneResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.client.automation.MinecraftCategoryZoneResolverTest;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.CategoryZoneOptions;
import dev.stowling.v2.model.SupportBlockAssignment;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SupportBlockRoutingTest {
    private static SupportBlockAssignment selected(String id, int column) {
        return new SupportBlockAssignment(id, DIM, pos(column));
    }

    private static CategoryZoneDefinition checked(CategoryScanSnapshot world, List<SupportBlockAssignment> choices) {
        var result = CategoryScanEngine.evaluate(world, layout(), OPTIONS, (stage, data) -> {}, List.of(), choices);
        return zone(result, choices, OPTIONS);
    }

    private static CategoryZoneDefinition zone(CategoryScanResult result, List<SupportBlockAssignment> choices,
            CategoryZoneOptions options) {
        return new CategoryZoneDefinition(UUID.randomUUID(), "Actual", result.bindings(), null, options, AREA,
                result.scan(), choices);
    }

    private static CategoryZoneResult resolve(CategoryZoneDefinition zone, CategoryScanSnapshot world) {
        var result = MinecraftCategoryZoneResolverTest.resolveObserved(zone, world, null);
        assertTrue(result.succeeded(), result.message());
        return result;
    }

    private static void verify(CategoryZoneDefinition zone, CategoryScanSnapshot world) {
        var result = resolve(zone, world);
        for (var assignment : zone.supportBlockAssignments()) {
            int x = assignment.position().x();
            assertEquals(List.of(chest(x).position()), result.categories().get(assignment.itemId()).stream()
                    .map(ContainerTarget::position).toList());
            assertEquals(x % 3 != 0, result.categories().get(IRON).stream()
                    .anyMatch(target -> target.position().equals(chest(x).position())));
        }
    }

    @Test
    void oneOfOneHundredIncludingAnEmptyColumnSurvivesRefreshAndRescan() {
        var world = warehouse(false, -1, -1, -1);
        for (int x : List.of(7, 9)) {
            var choices = List.of(selected(QUARTZ, x));
            var zone = checked(world, choices);
            assertTrue(zone.scan().slices().get(x).reason().isEmpty());
            assertEquals(x == 9 ? 67 : 66, zone.bindings().size());
            verify(zone, world);
            var refreshed = CategoryScanEngine.refresh(world, zone.scan(), OPTIONS, (s, d) -> {}, choices);
            verify(zone(refreshed, choices, OPTIONS), world);
            var preview = CategoryScanEngine.preview(world, OPTIONS, (s, d) -> {}, choices);
            var rescanned = CategoryRescan.fromPrevious(preview, zone.scan());
            verify(zone(rescanned, choices, OPTIONS), world);
        }
        var cleared = checked(world, List.of());
        assertFalse(resolve(cleared, world).categories().containsKey(QUARTZ));
        assertFalse(cleared.scan().slices().get(9).reason().isEmpty());
    }

    @Test
    void movingTheBankWhileKeepingThePhysicalSupportRequiresExplicitConfirmation() {
        var world = warehouse(false, -1, -1, -1);
        var choices = List.of(selected(QUARTZ, 9));
        var original = layout();
        var template = original.templates().getFirst();
        var moved = new dev.stowling.v2.model.CategoryBindingDefinition(template.id(), template.markerArea(),
                new dev.stowling.v2.model.AreaBounds(0, 64, 0, 0, 64, 0), template.ruleId(),
                template.ignoredMarkerBlockIds(), List.of());
        var view = SupportBlockSelection.inspect(world, original, OPTIONS, choices, List.of());
        assertThrows(IllegalArgumentException.class, () ->
                view.checkPreviousColumns(original.withTemplates(List.of(moved)), choices));
        view.checkPreviousColumns(original, choices);
    }

    @Test
    void supportOnlyWarehouseStillFindsThePreviouslySelectedCellWhenRescanned() {
        var initial = warehouse(false, -1, -1, -1);
        var bare = new CategoryScanSnapshot(AREA, DIM, initial.blocks(), initial.markers().stream()
                .filter(m -> m.itemId().equals(QUARTZ)).toList());
        var choices = List.of(selected(QUARTZ, 9));
        var preview = CategoryScanEngine.preview(bare, OPTIONS, (s, d) -> {}, choices);
        assertEquals(1, preview.bindings().size());
        assertEquals(chest(9).bounds(), preview.bindings().getFirst().storageArea());
    }

    @Test
    void fourMaterialsRebindIndependentlyAndNeverFallBackToANeighbor() {
        var world = warehouse(true, -1, -1, -1);
        var choices = new ArrayList<SupportBlockAssignment>();
        for (int i = 0; i < TYPES.size(); i++) choices.add(selected(TYPES.get(i), 8 + i));
        verify(checked(world, choices), world);
        choices.set(3, selected(TYPES.get(3), 15));
        var edited = checked(world, choices);
        verify(edited, world);
        for (var broken : List.of(warehouse(true, -1, 15, -1), warehouse(true, -1, -1, 15),
                warehouse(true, 15, -1, -1))) {
            var result = resolve(edited, broken);
            assertFalse(result.categories().containsKey(TYPES.get(3)));
            for (int i = 0; i < 3; i++) {
                assertEquals(chest(8 + i).position(), result.categories().get(TYPES.get(i)).getFirst().position());
            }
            assertEquals(pos(15), edited.supportBlockAssignments().getLast().position());
        }
        verify(edited, world);
    }

    @Test
    void existingSameAndDifferentManualTargetsAreKeptOnceAndReported() {
        var world = warehouse(false, -1, -1, -1);
        var assignments = List.of(selected(QUARTZ, 9));
        var bindings = List.of(9, 7).stream().map(x -> new dev.stowling.v2.model.CategoryItemBinding(
                "manual" + x, "container", "", chest(x).partner(), QUARTZ, false)).toList();
        var options = new CategoryZoneOptions("selection", "marker", "bulk", "inside-box", "", true,
                QUARTZ, null, false, List.of(), false, true, bindings);
        var evaluated = CategoryScanEngine.evaluate(world, layout(), options, (s, d) -> {}, List.of(), assignments);
        var result = resolve(zone(evaluated, assignments, options), world);
        assertEquals(List.of(chest(9).position(), chest(7).position()),
                result.categories().get(QUARTZ).stream().map(ContainerTarget::position).toList());
        var view = SupportBlockSelection.inspect(world, evaluated.scan(), options, assignments, List.of());
        assertTrue(view.items().getFirst().conflictNote().contains("manual7"));
    }
}
