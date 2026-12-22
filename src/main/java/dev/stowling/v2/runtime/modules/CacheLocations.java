package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerScanResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.TemporaryContainerResolver;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class CacheLocations {
    private CacheLocations() {
    }

    /** One physical container and the individual point/region references that selected it. */
    public record Location(ContainerTarget target, Map<ResourceReference, Optional<RegionStorageMode>> sources) {
        public Location {
            RegionStorageMode selected = null;
            for (var mode : sources.values()) {
                if (mode.isEmpty()) continue;
                if (selected != null && selected != mode.get()) {
                    throw conflict(target, selected, mode.get());
                }
                selected = mode.get();
            }
            sources = Map.copyOf(sources);
        }

        public Optional<RegionStorageMode> effectiveStorageMode() {
            for (var mode : sources.values()) {
                if (mode.isPresent()) return mode;
            }
            return Optional.empty();
        }
    }

    private static IllegalStateException conflict(ContainerTarget target, RegionStorageMode first,
            RegionStorageMode second) {
        var p = target.physicalPosition();
        return new IllegalStateException("箱子 (%d, %d, %d) 储存方式冲突：%s 与 %s"
                .formatted(p.x(), p.y(), p.z(), modeLabel(first), modeLabel(second)));
    }

    private static String modeLabel(RegionStorageMode mode) {
        return switch (mode) {
            case NORMAL -> "普通散装";
            case BOX_MIXED -> "杂盒";
            case BOX_PURE -> "纯盒";
        };
    }

    /** Compatibility view for callers that only need the physical containers. */
    public static ContainerScanResult scan(TaskExecutionContext context, ResourceReference ref,
            Set<String> types, int maxVolume, boolean complete) {
        try {
            return ContainerScanResult.success(resolve(context, ref, types, maxVolume, complete)
                    .stream().map(Location::target).toList());
        } catch (IllegalStateException failure) {
            return ContainerScanResult.failure(failure.getMessage());
        }
    }

    public static List<Location> resolve(TaskExecutionContext context, ResourceReference ref) {
        return resolve(context, ref, TemporaryContainerResolver.TYPES, 1_000_000, true);
    }

    private static List<Location> resolve(TaskExecutionContext context, ResourceReference ref,
            Set<String> types, int maxVolume, boolean complete) {
        var warehouse = ref.type() == ResourceType.WAREHOUSE ? context.warehouses().get(ref.uuid()) : null;
        if (ref.type() == ResourceType.WAREHOUSE && warehouse == null) {
            throw new IllegalStateException("引用的仓库不存在");
        }
        List<ResourceReference> locations = warehouse != null
                ? warehouse.members().stream().map(ResourceReference::parse).toList()
                : List.of(ref);
        record Member(ResourceReference ref, Optional<RegionStorageMode> mode, List<ContainerTarget> targets) {}
        var members = new ArrayList<Member>();
        var pairs = new HashMap<BlockPosition, ContainerTarget>();
        for (var location : locations) {
            var region = bounds(context, location);
            if (region == null) continue;
            var result = complete ? context.containerRegions().scanComplete(region, types, maxVolume)
                    : context.containerRegions().scan(region, types, maxVolume);
            if (!result.succeeded()) {
                throw new IllegalStateException(region.name() + "：" + result.message());
            }
            members.add(new Member(location, region.effectiveStorageMode(), result.containers()));
            // A later scan may be the first one to identify the partner of a point.
            for (var target : result.containers()) {
                if (target.partner() == null) continue;
                pairs.putIfAbsent(target.position(), target);
                pairs.putIfAbsent(target.partner(), target);
            }
        }
        var containers = new LinkedHashMap<BlockPosition, ContainerTarget>();
        var sources = new HashMap<BlockPosition, Map<ResourceReference, Optional<RegionStorageMode>>>();
        var stock = context.workspace().warehouse();
        for (var member : members) {
            for (var hit : member.targets()) {
                var target = pairs.getOrDefault(hit.position(), hit);
                var key = stock.position(target);
                containers.putIfAbsent(key, target);
                sources.computeIfAbsent(key, ignored -> new LinkedHashMap<>()).put(member.ref(), member.mode());
            }
        }
        if (ref.type() != ResourceType.REGION && containers.isEmpty()) {
            String name = warehouse == null ? "所选点位" : warehouse.name();
            throw new IllegalStateException(name + "在当前维度没有可用容器");
        }
        var range = containers.entrySet().stream()
                .map(entry -> new Location(entry.getValue(), sources.get(entry.getKey()))).toList();
        if (members.stream().anyMatch(member -> member.mode().isPresent())) {
            checkOverlaps(context, locations, range);
        }
        return range;
    }

    // A single selected storage region may share a chest with another saved region.
    // Compare bounds only. Other regions never add sources, targets or scans to the request.
    private static void checkOverlaps(TaskExecutionContext context, List<ResourceReference> members, List<Location> range) {
        var otherAreas = new EnumMap<RegionStorageMode, List<AreaBounds>>(RegionStorageMode.class);
        for (var region : context.regions().values()) {
            var mode = region.effectiveStorageMode();
            if (mode.isEmpty() || members.contains(ResourceReference.of(ResourceType.REGION, region.id()))) continue;
            otherAreas.computeIfAbsent(mode.get(), ignored -> new ArrayList<>()).add(
                    new AreaBounds(region.firstX(), region.firstY(), region.firstZ(),
                            region.secondX(), region.secondY(), region.secondZ()));
        }
        if (otherAreas.isEmpty()) return;
        for (var location : range) {
            var selected = location.effectiveStorageMode();
            if (selected.isEmpty()) continue;
            var target = location.target();
            for (var other : otherAreas.entrySet()) {
                if (selected.get() == other.getKey()) continue;
                for (var bounds : other.getValue()) {
                    if (bounds.contains(target.position())
                            || target.partner() != null && bounds.contains(target.partner())) {
                        throw conflict(target, selected.get(), other.getKey());
                    }
                }
            }
        }
    }

    public static boolean inCurrentDimension(TaskExecutionContext context, CoordinatePoint point) {
        return TaskModuleSupport.dimensionMatches(context, point);
    }

    private static RegionDefinition bounds(TaskExecutionContext context, ResourceReference ref) {
        if (ref.type() == ResourceType.REGION) {
            return ResourceReferenceSupport.region(context, ref);
        }
        var point = ResourceReferenceSupport.coordinate(context, ref);
        if (!inCurrentDimension(context, point)) return null;
        return new RegionDefinition(point.id(), point.name(), point.x(), point.y(), point.z(),
                point.x(), point.y(), point.z());
    }
}
