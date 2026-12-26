package dev.stowling.client.modules;

import com.stowling.modules.scan.BoxScanArea;
import com.stowling.modules.scan.ScanArea;
import com.stowling.modules.scan.SphereScanArea;
import com.stowling.modules.scheduler.CacheRefreshParameters;
import com.stowling.modules.scheduler.InterruptMode;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.TaskAreaSelection;
import dev.stowling.v2.model.TaskDefinition;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;

public final class RefreshCacheAreaResolver {
    private RefreshCacheAreaResolver() {
    }

    public static CacheRefreshParameters resolve(AppConfig config, TaskDefinition task,
            Identifier dimension) {
        var step = new TaskAreaSelection(config).resolve(task.steps().getFirst());
        var refresh = ContainerCacheRefresh.from(step.parameters());
        var areas = new LinkedHashSet<ScanArea>();
        for (var ref : refresh.targets()) {
            add(config, ref, dimension, refresh, areas);
        }
        var mode = task.cleanupPolicy().yieldMode();
        return new CacheRefreshParameters(List.copyOf(areas), refresh.chests(), refresh.barrels(),
                refresh.shulkerBoxes(), true, refresh.smartRefresh(),
                mode == null ? InterruptMode.IMMEDIATE : InterruptMode.valueOf(mode.name()));
    }

    private static void add(AppConfig config, ResourceReference ref, Identifier dimension,
            ContainerCacheRefresh refresh, Set<ScanArea> areas) {
        var id = ref.uuid();
        switch (ref.type()) {
            case REGION -> {
                var region = config.regions().stream().filter(r -> r.id().equals(id))
                        .findFirst().orElseThrow(() -> new IllegalArgumentException("区域不存在"));
                areas.add(box(dimension, bounds(region)));
            }
            case COORDINATE -> {
                var point = config.coordinates().stream().filter(p -> p.id().equals(id))
                        .findFirst().orElseThrow(() -> new IllegalArgumentException("坐标点不存在"));
                checkDimension(point.dimension(), dimension);
                var pos = new BlockPos(point.x(), point.y(), point.z());
                areas.add(point.radius() == null || point.radius() == 0
                        ? new BoxScanArea(dimension, pos, pos)
                        : new SphereScanArea(dimension, pos, point.radius()));
            }
            case WAREHOUSE -> {
                var warehouse = config.coordinateCatalog().warehouses().stream()
                        .filter(w -> w.id().equals(id)).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("储存区不存在"));
                for (String member : warehouse.members()) {
                    add(config, ResourceReference.parse(member), dimension, refresh, areas);
                }
            }
            case CATEGORY_ZONE -> {
                var zone = config.categoryZones().stream().filter(z -> z.id().equals(id))
                        .findFirst().orElseThrow(() -> new IllegalArgumentException("分类区不存在"));
                if (zone.scan() != null) {
                    checkDimension(zone.scan().dimension(), dimension);
                }
                var overall = zone.overallArea();
                if (overall == null && zone.scan() != null) {
                    overall = zone.scan().area();
                }
                if (!refresh.categoryStorageOnly(ref) && overall != null) {
                    areas.add(box(dimension, overall));
                } else {
                    for (var binding : zone.bindings()) {
                        areas.add(box(dimension, binding.storageArea()));
                        if (refresh.scanMarkers() && !refresh.categoryStorageOnly(ref)) {
                            areas.add(box(dimension, binding.markerArea()));
                        }
                    }
                }
            }
            default -> throw new IllegalArgumentException("不支持的刷新范围");
        }
    }

    static AreaBounds bounds(dev.stowling.v2.model.RegionDefinition region) {
        return new AreaBounds(region.firstX(), region.firstY(), region.firstZ(),
                region.secondX(), region.secondY(), region.secondZ());
    }

    private static BoxScanArea box(Identifier dimension, AreaBounds area) {
        return new BoxScanArea(dimension,
                new BlockPos(area.firstX(), area.firstY(), area.firstZ()),
                new BlockPos(area.secondX(), area.secondY(), area.secondZ()));
    }

    private static void checkDimension(String expected, Identifier dimension) {
        if (expected != null && !expected.isBlank() && !expected.equals(dimension.toString())) {
            throw new IllegalArgumentException("刷新范围与当前维度不一致");
        }
    }
}
