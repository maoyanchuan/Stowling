package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.TemporaryContainerResolver;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.modules.CacheLocations;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import java.util.*;
import java.util.function.Function;

/** Source order breaks ties. Every physical container passes the same exclusion before inventory is read. */
public final class RestockSources {
    private RestockSources() {}

    // A null reference selects the globally configured robot warehouse.
    public record Source(ResourceReference ref) {
        public static Source globalRobotWarehouse() { return new Source(null); }
    }

    public static List<ContainerTarget> resolve(TaskExecutionContext context, List<Source> sources,
            List<CategoryZoneDefinition> targetZones, StorageAutomationSettings settings,
            List<ContainerTarget> taskEmptyBoxSupplies) {
        var forbidden = new HashSet<>(settings.emptyBoxContainers());
        for (var id : settings.emptyBoxCoordinateIds()) {
            var point = context.coordinates().get(id);
            if (point == null) throw new IllegalArgumentException("空盒供应箱引用的坐标不存在");
            if (CacheLocations.inCurrentDimension(context, point))
                forbidden.add(new BlockPosition(point.x(), point.y(), point.z()));
        }
        taskEmptyBoxSupplies.forEach(t -> forbidden.addAll(t.entrances()));
        var bounds = new ArrayList<AreaBounds>();
        targetZones.forEach(zone -> zone.bindings().forEach(b -> bounds.add(b.storageArea())));
        for (var zone : context.categoryZones().values()) {
            if (zone.scan() != null && !context.navigation().isInDimension(zone.scan().dimension())) continue;
            for (var binding : zone.bindings()) {
                if (ContainerContentsCategoryRule.ID.equals(binding.ruleId())) bounds.add(binding.markerArea());
                context.categoryMarkerCache().contents(binding.id()).ifPresent(map -> forbidden.addAll(map.keySet()));
            }
        }
        var unique = new LinkedHashMap<BlockPosition, ContainerTarget>();
        for (var source : sources) {
            var refs = source.ref() == null ? globalWarehouse(context, settings) : List.of(source.ref());
            for (var ref : refs) {
                for (var box : containers(context, ref)) {
                    boolean excluded = box.entrances().stream().anyMatch(p -> forbidden.contains(p)
                            || bounds.stream().anyMatch(a -> a.contains(p)));
                    if (!excluded) unique.putIfAbsent(box.physicalPosition(), box);
                }
            }
        }
        return List.copyOf(unique.values());
    }

    private static List<ResourceReference> globalWarehouse(TaskExecutionContext context, StorageAutomationSettings settings) {
        var defaults = new ArrayList<ResourceReference>();
        for (var id : settings.robotWarehouseCoordinateIds()) {
            var point = context.coordinates().get(id);
            if (point == null) throw new IllegalArgumentException("机器人仓库引用的坐标不存在");
            if (CacheLocations.inCurrentDimension(context, point)) {
                defaults.add(new ResourceReference(ResourceType.COORDINATE, id.toString()));
            }
        }
        settings.robotWarehouseRegionIds().forEach(id -> defaults.add(new ResourceReference(ResourceType.REGION, id.toString())));
        if (defaults.isEmpty()) throw new IllegalStateException("当前维度没有配置机器人仓库");
        return defaults;
    }

    private static List<ContainerTarget> containers(TaskExecutionContext context, ResourceReference ref) {
        if (ref.type() == ResourceType.CATEGORY_ZONE)
            return context.storageAutomation().warehouseManagement(context).sources(ref, Set.of());
        if (ref.type() != ResourceType.WAREHOUSE && ref.type() != ResourceType.COORDINATE
                && ref.type() != ResourceType.REGION) throw new IllegalArgumentException("不支持的原料来源");
        var scan = CacheLocations.scan(context, ref, TemporaryContainerResolver.TYPES, 1_000_000, true);
        if (!scan.succeeded()) throw new IllegalStateException(scan.message());
        return scan.containers();
    }

    /** ordinal distinguishes identical physical boxes from the same chest in this read. */
    public record Box(ContainerTarget source, int ordinal, String key, Map<String, Integer> contents) {
        public Box { contents = Map.copyOf(contents); }
    }
    public record Loose(ContainerTarget source, String key, int count) {}
    public record Ledger(List<Box> boxes, List<Loose> loose, Map<String, Integer> available,
            List<ContainerTarget> unknown) {}

    public static Ledger inventory(List<ContainerTarget> sources, Function<ContainerTarget, Optional<RestockStock>> reads) {
        var boxes = new ArrayList<Box>();
        var loose = new ArrayList<Loose>();
        var unknown = new ArrayList<ContainerTarget>();
        var available = new LinkedHashMap<String, Integer>();
        for (var source : ContainerTarget.distinct(sources)) {
            var read = reads.apply(source);
            if (read.isEmpty()) {
                unknown.add(source);
                continue;
            }
            int ordinal = 0;
            for (var stack : read.get().stacks()) {
                if (ItemIdentity.isBox(stack.key()) && !stack.inside().isEmpty()) {
                    for (int i = 0; i < stack.count(); i++) {
                        boxes.add(new Box(source, ordinal++, stack.key(), stack.inside()));
                        stack.inside().forEach((key, n) -> addMaterial(available, key, n));
                    }
                } else if (addMaterial(available, stack.key(), stack.count())) {
                    loose.add(new Loose(source, stack.key(), stack.count()));
                }
            }
        }
        return new Ledger(List.copyOf(boxes), List.copyOf(loose), Map.copyOf(available), List.copyOf(unknown));
    }

    private static boolean addMaterial(Map<String, Integer> totals, String key, int n) {
        if (WarehouseModule.ItemUse.MATERIAL.stockId(key) == null) return false;
        totals.merge(key, n, Math::addExact);
        return true;
    }
}

