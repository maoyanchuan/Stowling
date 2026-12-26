package dev.stowling.client.modules;

import com.stowling.modules.scan.BoxScanArea;
import com.stowling.modules.scan.ScanArea;
import com.stowling.modules.scan.SphereScanArea;
import com.stowling.modules.scheduler.PreemptionMode;
import com.stowling.modules.warehouse.WarehouseScope;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.AutoEatOptions;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.TaskDefinition;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;

public final class AutoEatRefillResolver {
    private AutoEatRefillResolver() {
    }

    public static AutoEatParameters resolve(AppConfig config, TaskDefinition task,
            Identifier dimension) {
        if (dimension == null) {
            throw new IllegalStateException("请先进入游戏世界后再执行自动进食");
        }
        AutoEatOptions options = task.autoEatOptions();
        var step = task.steps().getFirst();
        String foodItemId = step.parameters().get(ConfigValidator.FOOD_ITEM_ID);
        int threshold = parseThreshold(step.parameters()
                .get(ConfigValidator.FOOD_LEVEL_THRESHOLD));
        boolean stopWhenFull = options == null || options.stopWhenFull();
        boolean autoRefill = options != null && options.autoRefill();
        int refillCount = options == null
                ? AutoEatOptions.DEFAULT_REFILL_COUNT : options.refillCount();
        boolean special = options == null || options.special();
        PreemptionMode mode = special ? PreemptionMode.PAUSE : PreemptionMode.INTERRUPT;

        List<BlockPos> directContainers = new ArrayList<>();
        WarehouseScope refillScope = null;
        if (autoRefill) {
            String rawSource = options.sourceRef();
            if (rawSource == null || rawSource.isBlank()) {
                rawSource = step.parameters().get(ConfigValidator.TARGET_REF);
            }
            if (rawSource != null && !rawSource.isBlank()) {
                var areas = new LinkedHashSet<ScanArea>();
                collectSource(config, ResourceReference.parse(rawSource), dimension,
                        directContainers, areas);
                if (!areas.isEmpty()) {
                    List<WarehouseScope.Area> regions = areas.stream()
                            .<WarehouseScope.Area>map(area -> new WarehouseScope.Region(
                                    area, WarehouseScope.Mode.TASK))
                            .toList();
                    refillScope = new WarehouseScope(regions, WarehouseScope.Filter.ANY, Set.of());
                }
            }
        }
        return new AutoEatParameters(foodItemId, threshold, stopWhenFull, autoRefill,
                refillCount, special, mode, dimension, directContainers, refillScope);
    }

    private static int parseThreshold(String value) {
        if (value == null || value.isBlank()) {
            return 18;
        }
        return Integer.parseInt(value.strip());
    }

    private static void collectSource(AppConfig config, ResourceReference ref, Identifier dimension,
            List<BlockPos> directContainers, Set<ScanArea> areas) {
        var id = ref.uuid();
        switch (ref.type()) {
            case COORDINATE -> {
                var point = config.coordinates().stream()
                        .filter(item -> item.id().equals(id))
                        .findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("食物来源坐标点不存在"));
                checkDimension(point.dimension(), dimension);
                BlockPos pos = new BlockPos(point.x(), point.y(), point.z());
                if (point.radius() == null || point.radius() == 0) {
                    directContainers.add(pos);
                } else {
                    areas.add(new SphereScanArea(dimension, pos, point.radius()));
                }
            }
            case REGION -> {
                var region = config.regions().stream()
                        .filter(item -> item.id().equals(id))
                        .findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("食物来源区域不存在"));
                areas.add(box(dimension, RefreshCacheAreaResolver.bounds(region)));
            }
            case WAREHOUSE -> {
                var warehouse = config.coordinateCatalog().warehouses().stream()
                        .filter(item -> item.id().equals(id))
                        .findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("食物来源储存区不存在"));
                for (String member : warehouse.members()) {
                    collectSource(config, ResourceReference.parse(member), dimension,
                            directContainers, areas);
                }
            }
            case CATEGORY_ZONE -> {
                var zone = config.categoryZones().stream()
                        .filter(item -> item.id().equals(id))
                        .findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("食物来源分类区不存在"));
                if (zone.scan() != null) {
                    checkDimension(zone.scan().dimension(), dimension);
                }
                if (!zone.bindings().isEmpty()) {
                    for (var binding : zone.bindings()) {
                        areas.add(box(dimension, binding.storageArea()));
                    }
                } else if (zone.overallArea() != null) {
                    areas.add(box(dimension, zone.overallArea()));
                } else if (zone.scan() != null && zone.scan().area() != null) {
                    areas.add(box(dimension, zone.scan().area()));
                }
            }
            case FOLDER -> {
                var folder = config.coordinateCatalog().folders().stream()
                        .filter(item -> item.id().equals(id))
                        .findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("食物来源文件夹不存在"));
                var entryIds = config.coordinateCatalog().placements().entrySet().stream()
                        .filter(entry -> folder.id().equals(entry.getValue()))
                        .map(java.util.Map.Entry::getKey)
                        .toList();
                for (String member : entryIds) {
                    collectSource(config, ResourceReference.parse(member), dimension,
                            directContainers, areas);
                }
            }
            default -> throw new IllegalArgumentException("不支持的食物来源类型");
        }
    }

    private static BoxScanArea box(Identifier dimension, AreaBounds area) {
        return new BoxScanArea(dimension,
                new BlockPos(area.firstX(), area.firstY(), area.firstZ()),
                new BlockPos(area.secondX(), area.secondY(), area.secondZ()));
    }

    private static void checkDimension(String expected, Identifier dimension) {
        if (expected != null && !expected.isBlank() && !expected.equals(dimension.toString())) {
            throw new IllegalArgumentException("食物来源与当前维度不一致");
        }
    }
}
