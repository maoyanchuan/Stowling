package dev.stowling.v2.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.CategoryMarker;
import dev.stowling.v2.category.CategoryMarkerSource;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryPositionDraft;
import dev.stowling.v2.model.CategoryZoneOptions;
import dev.stowling.v2.model.SupportBlockAssignment;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SupportBlockSelectionTest {
    static final String DIM = "minecraft:overworld";
    static final String IRON = "minecraft:iron_ingot";
    static final String QUARTZ = "minecraft:quartz_block";
    static final List<String> TYPES = List.of(QUARTZ, "minecraft:smooth_quartz", "minecraft:quartz_stairs",
            "minecraft:smooth_quartz_stairs");
    static final AreaBounds AREA = new AreaBounds(0, 64, 1, 99, 65, 3);
    static final CategoryZoneOptions OPTIONS = options(List.of());

    static CategoryZoneOptions options(List<CategoryPositionDraft> excluded) {
        return new CategoryZoneOptions("selection", "marker", "bulk", "inside-box", "", true,
                String.join(" ", TYPES), null, !excluded.isEmpty(), excluded, false, false, List.of());
    }

    static BlockPosition pos(int x) {
        return new BlockPosition(x, 64, 3);
    }

    static CategoryScanBlock chest(int x) {
        return new CategoryScanBlock(new BlockPosition(x, 64, 1), "minecraft:chest", "chest", "east",
                new BlockPosition(x, 64, 2), 0, false);
    }

    static CategoryScanDefinition layout() {
        var id = UUID.randomUUID();
        var group = new CategoryBindingDefinition(id, new AreaBounds(0, 64, 3, 0, 65, 3),
                chest(0).bounds(), "DIRECT_BLOCK_ID", TYPES, List.of());
        return new CategoryScanDefinition(AREA, DIM, "X", 1, 0, 100, List.of(group),
                List.of(chest(0)), List.of(), null, Map.of(id, List.of(pos(0))),
                Map.of(id, pos(0).offset(0, 1, 0)), List.of());
    }

    static CategoryScanSnapshot warehouse(boolean mixed, int missingBox, int changed, int removed) {
        var blocks = new ArrayList<CategoryScanBlock>();
        var markers = new ArrayList<CategoryMarker>();
        var frames = new ArrayList<CategoryScanSnapshot.Frame>();
        for (int x = 0; x < 100; x++) {
            if (x != missingBox) blocks.add(chest(x));
            if (x == removed) continue;
            String id = x == changed ? "minecraft:brick_block" : mixed ? TYPES.get(x % 4) : QUARTZ;
            blocks.add(new CategoryScanBlock(pos(x), id, "quartz", "north", null, 0, false));
            markers.add(new CategoryMarker(pos(x), id));
            if (x % 3 != 0) {
                var cell = pos(x).offset(0, 1, 0);
                frames.add(new CategoryScanSnapshot.Frame(cell, pos(x), IRON));
                markers.add(new CategoryMarker(cell, IRON, CategoryMarkerSource.ITEM_FRAME, -1));
            }
        }
        return new CategoryScanSnapshot(AREA, DIM, blocks, markers, Map.of(), frames);
    }

    @Test
    void actualPositionsIncludeEmptyColumnsAndCountBothHalvesOnce() {
        var scan = layout();
        var world = warehouse(false, -1, -1, -1);
        var view = SupportBlockSelection.inspect(world, scan, OPTIONS, List.of(), List.of("minecraft:stone"));
        assertEquals(5, view.items().size());
        var candidates = view.items().getFirst().candidates();
        assertEquals(100, candidates.size());
        assertEquals(List.of(IRON), candidates.get(7).displayItems());
        assertEquals("第 8 列", candidates.get(7).columnLabel());
        assertEquals(List.of(chest(7).position()), candidates.get(7).storagePositions());
        assertTrue(candidates.get(9).displayItems().isEmpty());
        assertTrue(candidates.get(9).available());
        assertTrue(view.items().getLast().candidates().isEmpty());
    }

    @Test
    void overlappingOwnersAndIndependentExceptionsAreNotOverwritten() {
        var scan = layout();
        var world = warehouse(false, -1, -1, -1);
        var previous = scan.templates().getFirst();
        var independent = new CategoryBindingDefinition(UUID.randomUUID(), previous.markerArea(),
                previous.storageArea(), previous.ruleId(), List.of(), List.of(), null, null, false, "例外", true,
                new CategoryZoneOptions("selection", "marker", "bulk", "inside-box", "", false, ""));
        var choice = List.of(new SupportBlockAssignment(QUARTZ, DIM, pos(7)));
        for (var groups : List.of(List.of(independent), List.of(previous, independent))) {
            var view = SupportBlockSelection.inspect(world, scan.withTemplates(groups), OPTIONS, choice, List.of());
            var item = view.items().getFirst();
            assertTrue(item.stale());
            assertTrue(item.problem().contains(groups.size() == 1 ? "独立" : "多个组"));
            assertThrows(IllegalArgumentException.class, () -> view.validateChanges(List.of()));
        }
    }

    @Test
    void exclusionsMissingTargetsAndWrongDimensionsAreNeverSubstituted() {
        var scan = layout();
        var world = warehouse(false, 7, 8, 9);
        var rules = options(List.of(CategoryPositionDraft.of(pos(10))));
        for (var entry : Map.of(7, "箱子", 8, "材质", 9, "拆除", 10, "排除", 105, "选区", 11, "维度").entrySet()) {
            var selection = new SupportBlockAssignment(QUARTZ, entry.getKey() == 11
                    ? "minecraft:the_nether" : DIM, pos(entry.getKey()));
            var result = SupportBlockSelection.inspect(world, scan, rules, List.of(selection), List.of());
            var item = result.items().getFirst();
            assertTrue(item.stale());
            assertTrue(item.problem().contains(entry.getValue()), item.problem());
            assertEquals(selection.position(), item.selectedPosition());
            assertThrows(IllegalArgumentException.class, () -> result.validateChanges(List.of()));
            result.validateChanges(List.of(selection));
        }
    }
}
