package dev.stowling.v2.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import java.util.List;
import org.junit.jupiter.api.Test;

class CategoryScanAssignmentTest {
    @Test
    void adjacentGroupsDoNotIndependentlyClaimTheSameDisplay() {
        var first = List.of(choice(0, 10), choice(1, 10));
        var second = List.of(choice(1, 10), choice(2, 10));
        var third = List.of(choice(2, 10));
        var result = CategoryScanAssignment.assign(List.of(first, second, third));
        assertEquals(List.of(0, 1, 2), result.choices().stream()
                .map(value -> value.anchor().x()).toList());
        assertTrue(result.ambiguous().isEmpty());
    }

    @Test
    void competingAdjacentPairsKeepTheLessFrequentDisplayWithItsOnlyOwner() {
        var blocks = new java.util.ArrayList<CategoryScanBlock>();
        var markers = new java.util.ArrayList<dev.stowling.v2.category.CategoryMarker>();
        for (int z = 0; z < 12; z++) {
            for (int x : List.of(1, 4)) {
                var p = new BlockPosition(x, 1, z);
                blocks.add(new CategoryScanBlock(p, "minecraft:chest", "chest", "north",
                        p.offset(1, 0, 0), 0, false));
            }
            if (z % 3 == 0) markers.add(new dev.stowling.v2.category.CategoryMarker(
                    new BlockPosition(0, 1, z), "minecraft:stone"));
            markers.add(new dev.stowling.v2.category.CategoryMarker(new BlockPosition(3, 1, z),
                    z % 2 == 0 ? "minecraft:emerald_block" : "minecraft:diamond_block"));
            markers.add(new dev.stowling.v2.category.CategoryMarker(new BlockPosition(5, 2, z),
                    "minecraft:smooth_quartz"));
        }
        var world = new CategoryScanSnapshot(new AreaBounds(0, 0, 0, 6, 2, 11),
                "minecraft:overworld", blocks, markers);
        var scan = CategoryScanEngine.preview(world, CategoryScanEngineTest.ROLE_OPTIONS).scan();
        for (var group : scan.templates()) {
            int expected = group.storageArea().minX() == 1 ? 0 : 3;
            assertEquals(List.of(new BlockPosition(expected, 1, scan.templateIndex())),
                    scan.markerAnchors().get(group.id()));
        }
        assertTrue(scan.slices().stream().allMatch(slice -> slice.reason().isEmpty()));
    }

    @Test
    void equallyGoodSwapsAreReportedAsAmbiguities() {
        var options = List.of(choice(0, 10), choice(1, 10));
        var result = CategoryScanAssignment.assign(List.of(options, options));
        assertEquals(java.util.Set.of(0, 1), result.ambiguous());
    }

    @Test
    void strongerCombinedEvidenceCanDisplaceAnEarlierAssignment() {
        var result = CategoryScanAssignment.assign(List.of(
                List.of(choice(0, 100), choice(1, 99)),
                List.of(choice(0, 100), choice(2, 1))));
        assertEquals(List.of(1, 0), result.choices().stream()
                .map(value -> value.anchor().x()).toList());
        assertTrue(result.ambiguous().isEmpty());
    }

    private static CategoryScanAssignment.Choice choice(int x, long score) {
        return new CategoryScanAssignment.Choice(new BlockPosition(x, 64, 0),
                new AreaBounds(x, 64, 0, x, 64, 0), score);
    }
}
