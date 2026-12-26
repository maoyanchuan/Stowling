package dev.stowling.client.modules;

import com.stowling.modules.scan.BoxScanArea;
import com.stowling.modules.scan.ScanArea;
import com.stowling.modules.scan.SphereScanArea;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.AutoClassifyDefinition;
import dev.stowling.v2.model.CacheIntakePolicy;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.model.TaskTriggerDefinition;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;

public final class DroppedItemPickupResolver {
    private DroppedItemPickupResolver() {
    }

    public static boolean isPickupTask(TaskDefinition task) {
        return AutoClassifyDefinition.isPickupTask(task);
    }

    public static DroppedItemPickupParameters resolve(AppConfig config, TaskDefinition task,
            Identifier dimension) {
        if (!isPickupTask(task)) {
            throw new IllegalArgumentException("task is not a dropped item pickup task");
        }
        TaskStep step = task.steps().getFirst();
        ScanArea pickup = resolveAreas(config, ResourceReference.parse(step.parameters().get(ConfigValidator.AREA_REF)),
                dimension, true, step.parameters().get(ConfigValidator.PICKUP_RADIUS)).getFirst();
        List<ScanArea> caches = resolveAreas(config, ResourceReference.parse(step.parameters().get(ConfigValidator.CACHE_LOCATION_REF)),
                dimension, false, null);
        boolean packing = Boolean.parseBoolean(step.parameters().getOrDefault(ConfigValidator.CACHE_PACKING_ENABLED, "false"));
        int threshold = parseInt(step.parameters().get(ConfigValidator.CACHE_PACKING_THRESHOLD_PERCENT), 80);
        CacheIntakePolicy.PackingMode mode = parseMode(step.parameters().get(ConfigValidator.CACHE_PACKING_MODE));
        List<ScanArea> empty = List.of();
        String emptyRef = step.parameters().get(ConfigValidator.EMPTY_BOX_SOURCE_REF);
        if (packing && emptyRef != null && !emptyRef.isBlank()) {
            empty = resolveAreas(config, ResourceReference.parse(emptyRef), dimension, false, null);
        }
        String followUp = step.parameters().get(ConfigValidator.TASK_REF);
        int delay = parseInt(step.parameters().get(ConfigValidator.CREATE_DELAY_SECONDS), 0);
        return new DroppedItemPickupParameters(pickup, caches, empty, packing, threshold, mode,
                followUp, delay, dimension);
    }

    public static ScanArea resolveDetectionArea(AppConfig config, TaskTriggerDefinition trigger,
            Identifier dimension) {
        if (trigger.detectionRegionId() != null) {
            RegionDefinition region = config.regions().stream().filter(r -> r.id().equals(trigger.detectionRegionId()))
                    .findFirst().orElse(null);
            return region == null ? null : box(dimension, new AreaBounds(region.firstX(), region.firstY(), region.firstZ(),
                    region.secondX(), region.secondY(), region.secondZ()));
        }
        if (trigger.coordinateId() == null) return null;
        CoordinatePoint point = config.coordinates().stream().filter(p -> p.id().equals(trigger.coordinateId()))
                .findFirst().orElse(null);
        if (point == null || !matchesDimension(point.dimension(), dimension)) return null;
        int radius = trigger.radius() == null
                ? (point.radius() != null && point.radius() > 0
                        ? point.radius() : AutoClassifyDefinition.DEFAULT_PICKUP_RADIUS)
                : trigger.radius();
        return new SphereScanArea(dimension, new BlockPos(point.x(), point.y(), point.z()), radius);
    }

    private static List<ScanArea> resolveAreas(AppConfig config, ResourceReference ref, Identifier dimension,
            boolean pickup, String explicitRadius) {
        return switch (ref.type()) {
            case COORDINATE -> {
                CoordinatePoint point = config.coordinates().stream().filter(p -> p.id().equals(ref.uuid()))
                        .findFirst().orElseThrow(() -> new IllegalArgumentException("coordinate does not exist"));
                if (!matchesDimension(point.dimension(), dimension)) throw new IllegalArgumentException("dimension mismatch");
                BlockPos pos = new BlockPos(point.x(), point.y(), point.z());
                if (!pickup) yield List.of(point.radius() == null || point.radius() == 0
                        ? new BoxScanArea(dimension, pos, pos)
                        : new SphereScanArea(dimension, pos, point.radius()));
                int radius = explicitRadius == null || explicitRadius.isBlank()
                        ? point.radius() != null && point.radius() > 0
                        ? point.radius() : AutoClassifyDefinition.DEFAULT_PICKUP_RADIUS
                        : Integer.parseInt(explicitRadius);
                yield List.of(new SphereScanArea(dimension, pos, radius));
            }
            case REGION -> {
                RegionDefinition region = config.regions().stream().filter(r -> r.id().equals(ref.uuid()))
                        .findFirst().orElseThrow(() -> new IllegalArgumentException("region does not exist"));
                yield List.of(box(dimension, new AreaBounds(region.firstX(), region.firstY(), region.firstZ(),
                        region.secondX(), region.secondY(), region.secondZ())));
            }
            case WAREHOUSE -> {
                var warehouse = config.coordinateCatalog().warehouses().stream().filter(w -> w.id().equals(ref.uuid()))
                        .findFirst().orElseThrow(() -> new IllegalArgumentException("warehouse does not exist"));
                Set<ScanArea> areas = new LinkedHashSet<>();
                for (String member : warehouse.members()) {
                    areas.addAll(resolveAreas(config, ResourceReference.parse(member), dimension, pickup, explicitRadius));
                }
                if (areas.isEmpty()) throw new IllegalArgumentException("warehouse has no members");
                yield List.copyOf(areas);
            }
            default -> throw new IllegalArgumentException("unsupported area reference");
        };
    }

    private static BoxScanArea box(Identifier dimension, AreaBounds area) {
        return new BoxScanArea(dimension, new BlockPos(area.firstX(), area.firstY(), area.firstZ()),
                new BlockPos(area.secondX(), area.secondY(), area.secondZ()));
    }

    private static boolean matchesDimension(String expected, Identifier dimension) {
        return expected == null || expected.isBlank() || expected.equals(dimension.toString());
    }

    private static int parseInt(String value, int fallback) {
        if (value == null || value.isBlank()) return fallback;
        return Integer.parseInt(value);
    }

    private static CacheIntakePolicy.PackingMode parseMode(String value) {
        if (value == null || value.isBlank()) return CacheIntakePolicy.PackingMode.SAME_ITEM;
        return CacheIntakePolicy.PackingMode.valueOf(value);
    }
}
