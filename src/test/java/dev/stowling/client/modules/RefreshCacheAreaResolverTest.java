package dev.stowling.client.modules;

import com.stowling.modules.scan.BoxScanArea;
import com.stowling.modules.scan.SphereScanArea;
import com.stowling.modules.scheduler.InterruptMode;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.CoordinateCatalog;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskFolderDefinition;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskStep;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RefreshCacheAreaResolverTest {
    @Test
    void resolvesFolderAndWarehouseWithoutDuplicatingRegions() {
        var point = new CoordinatePoint(UUID.randomUUID(), "中心", 3, 64, 1,
                "minecraft:overworld", 5);
        var region = new RegionDefinition(UUID.randomUUID(), "库房", 4, 65, 4, 0, 64, 0);
        var folder = new TaskFolderDefinition(UUID.randomUUID(), "全部");
        var regionRef = "region:" + region.id();
        var warehouse = new CoordinateCatalog.Warehouse(UUID.randomUUID(), "仓库",
                List.of(regionRef, "coordinate:" + point.id()));
        var catalog = new CoordinateCatalog(List.of(folder), List.of(warehouse),
                Map.of(regionRef, folder.id(), "warehouse:" + warehouse.id(), folder.id()));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(point), List.of(),
                List.of(region), List.of(), List.of(), List.of(), List.of(), catalog);
        var step = TaskStep.action(UUID.randomUUID(), ContainerCacheRefresh.MODULE,
                Map.of("targetRef", "folder:" + folder.id(), "smartRefresh", "true",
                        "barrels", "false"));
        var task = new TaskDefinition(UUID.randomUUID(), "刷新", TaskPriority.NORMAL, false,
                List.of(step));
        var world = Identifier.parse("minecraft:overworld");
        var parameters = RefreshCacheAreaResolver.resolve(config, task, world);
        assertEquals(List.of(new BoxScanArea(world, new BlockPos(0, 64, 0),
                new BlockPos(4, 65, 4)), new SphereScanArea(world, new BlockPos(3, 64, 1), 5)),
                parameters.areas());
        assertEquals(true, parameters.onlyPendingReview());
        assertEquals(false, parameters.refreshBarrels());
        assertEquals(InterruptMode.IMMEDIATE, parameters.interruptMode());
        assertThrows(IllegalArgumentException.class, () -> RefreshCacheAreaResolver.resolve(
                config, task, Identifier.parse("minecraft:the_nether")));
    }
}
