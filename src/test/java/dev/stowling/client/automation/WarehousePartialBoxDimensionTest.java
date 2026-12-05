package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.TaskCleanupPolicy;
import dev.stowling.v2.model.TaskStorageExperiments;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeRegistry;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class WarehousePartialBoxDimensionTest {
    @Test
    void pointResolutionUsesOnlyTheRequestingTasksDimensionRule() {
        var nav = new NavigationPort() {
            public boolean isInDimension(String dimension) { return "minecraft:overworld".equals(dimension); }
            public NavigationStatus start(BlockPosition pos) { throw new AssertionError(); }
            public NavigationStatus status(BlockPosition pos) { throw new AssertionError(); }
            public void cancel() {}
        };
        var registry = TaskModuleRuntimeRegistry.unavailablePorts(nav);
        var id = UUID.randomUUID();
        var ref = ResourceReference.of(ResourceType.COORDINATE, id);
        for (var dimension : new String[] {null, "minecraft:overworld", "minecraft:the_nether"}) {
            var point = new CoordinatePoint(id, "未满盒", 1, 64, 2, dimension, null);
            for (boolean enabled : List.of(false, true)) {
                var workspace = new TaskRunWorkspace();
                workspace.configureCleanup(new TaskCleanupPolicy(null, null, List.of(), null, null,
                        new TaskStorageExperiments(false, false, false, enabled, false)));
                var context = new TaskExecutionContext(nav, registry.droppedItems(), registry.containerRegions(),
                        registry.containerTransfers(), registry.containerWithdrawals(), registry.categoryZones(),
                        Map.of(id, point), Map.of(), Map.of(), workspace);
                if (enabled && "minecraft:the_nether".equals(dimension)) {
                    assertThrows(IllegalStateException.class, () -> WarehouseLocations.partialBoxPoint(context, ref));
                } else {
                    assertEquals(new BlockPosition(1, 64, 2), WarehouseLocations.partialBoxPoint(context, ref));
                }
            }
        }
    }
}
