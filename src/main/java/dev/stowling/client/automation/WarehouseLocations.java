package dev.stowling.client.automation;

import dev.stowling.automation.ContainerRegionPort;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.EmptyBoxSupplyPlan;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.TemporaryContainerResolver;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
import dev.stowling.v2.config.StorageSettingsStore;
import dev.stowling.v2.model.CategoryStandingSubregions;
import dev.stowling.v2.model.CategoryZoneOptions;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.StorageAutomationSettings;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.runtime.modules.CacheLocations;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import net.minecraft.client.Minecraft;

/** Resolves the task's declared sources, deliveries, supplies and return facilities. */
final class WarehouseLocations {
    private final Minecraft minecraft;
    private final StorageSettingsStore settings;
    private final ContainerRegionPort containerRegions;
    private final Map<TaskRunWorkspace, List<ContainerTarget>> boxWarehouses = new WeakHashMap<>();

    WarehouseLocations(Minecraft minecraft, StorageSettingsStore settings, ContainerRegionPort containerRegions) {
        this.minecraft = minecraft;
        this.settings = settings;
        this.containerRegions = containerRegions;
    }

    List<ContainerTarget> resolve(List<BlockPosition> points, List<RegionDefinition> regions,
            Set<BlockPosition> excluded, String purpose) {
        var targets = TemporaryContainerResolver.resolve(points, regions, containerRegions, excluded, purpose);
        if (targets.isEmpty()) return targets;
        var unavailable = excluded.stream().map(point -> MinecraftContainerRegionScanner.physicalPosition(
                minecraft.level, new ContainerTarget(point, "container"))).collect(java.util.stream.Collectors.toSet());
        var unique = new LinkedHashMap<BlockPosition, ContainerTarget>();
        for (var target : targets) {
            var key = MinecraftContainerRegionScanner.physicalPosition(minecraft.level, target);
            if (unavailable.contains(key)) throw new IllegalStateException(purpose + "设施包含空盒供应箱");
            unique.putIfAbsent(key, target);
        }
        return List.copyOf(unique.values());
    }

    List<ContainerTarget> emptyBoxSources(TaskExecutionContext context) {
        var policy = context.workspace().cleanupPolicy().emptyBoxWarehouse();
        if (policy != null) {
            List<ContainerTarget> sources = new ArrayList<>(classificationCaches(context));
            sources.addAll(emptyBoxWarehouse(context));
            return EmptyBoxSupplyPlan.sources(sources,
                    context.workspace().selectedContainer().orElse(null), List.of());
        }
        List<ContainerTarget> caches = new ArrayList<>();
        context.workspace().containerScan().ifPresent(scan -> caches.addAll(scan.containers()));
        caches.addAll(context.workspace().cacheContainers());
        return EmptyBoxSupplyPlan.sources(caches,
                context.workspace().selectedContainer().orElse(null),
                taskStorage(context).emptyBoxContainers());
    }

    List<ContainerTarget> classificationCaches(TaskExecutionContext context) {
        List<ContainerTarget> caches = new ArrayList<>();
        context.workspace().containerScan().ifPresent(scan -> caches.addAll(scan.containers()));
        caches.addAll(context.workspace().cacheContainers());
        return EmptyBoxSupplyPlan.sources(caches, null, List.of());
    }

    List<ContainerTarget> emptyBoxWarehouse(TaskExecutionContext context) {
        var policy = context.workspace().cleanupPolicy().emptyBoxWarehouse();
        if (policy == null || !policy.enabled()) return List.of();
        return boxWarehouses.computeIfAbsent(context.workspace(), ignored -> {
            var scan = CacheLocations.scan(context, ResourceReference.parse(policy.warehouseRef()),
                    TemporaryContainerResolver.TYPES, 1_000_000, true);
            if (!scan.succeeded()) throw new IllegalStateException(scan.message());
            if (scan.containers().isEmpty()) {
                throw new IllegalStateException("空盒仓库中没有可用的箱子或木桶");
            }
            return scan.containers();
        });
    }

    List<ContainerTarget> overflowContainers(ResourceReference destination) {
        String dimension = minecraft.level.dimension().identifier().toString();
        List<BlockPosition> points = destination == null ? settings.overflowPositions(dimension)
                : destination.type() == ResourceType.COORDINATE
                        ? settings.overflowPositions(dimension, destination.uuid()) : List.of();
        List<RegionDefinition> regions = destination == null ? settings.overflowRegions()
                : destination.type() == ResourceType.REGION
                        ? settings.overflowRegions(destination.uuid()) : List.of();
        return resolve(points, regions,
                Set.copyOf(settings.resolved().emptyBoxContainers()), "溢出");
    }

    List<ContainerTarget> robotWarehouseContainers(TaskExecutionContext context,
            ResourceReference destination) {
        return warehouseRange(context, destination).stream().map(CacheLocations.Location::target).toList();
    }

    List<CacheLocations.Location> warehouseRange(TaskExecutionContext context, ResourceReference ref) {
        var range = CacheLocations.resolve(context, ref);
        var reserved = Set.copyOf(taskStorage(context).emptyBoxContainers());
        return range.stream().filter(location ->
                location.target().entrances().stream().noneMatch(reserved::contains)).toList();
    }

    List<ContainerTarget> materialSources(TaskExecutionContext context, ResourceReference ref) {
        if (ref.type() == ResourceType.WAREHOUSE || ref.type() == ResourceType.REGION) {
            return robotWarehouseContainers(context, ref);
        }
        if (ref.type() != ResourceType.CATEGORY_ZONE) throw new IllegalArgumentException("请选择普通区域、仓库或分类区");
        var zone = context.categoryZones().get(ref.uuid());
        if (zone == null) throw new IllegalArgumentException("取货分类区不存在");
        if (zone.scan() != null && !context.navigation().isInDimension(zone.scan().dimension())) {
            throw new IllegalStateException("当前维度与扫描分类区不同，请返回扫描时的维度");
        }
        var reserved = Set.copyOf(taskStorage(context).emptyBoxContainers());
        var sources = new ArrayList<ContainerTarget>();
        for (var binding : zone.bindings()) {
            var area = binding.storageArea();
            var region = new RegionDefinition(binding.id(), zone.name(), area.firstX(), area.firstY(),
                    area.firstZ(), area.secondX(), area.secondY(), area.secondZ());
            var scan = context.containerRegions().scanComplete(region, TemporaryContainerResolver.TYPES, 1_000_000);
            if (!scan.succeeded()) throw new IllegalStateException(scan.message());
            var policy = CategoryZoneOptions.classificationStoragePolicy(null, binding.storagePolicy(), false);
            for (var target : scan.containers()) {
                if (target.entrances().stream().anyMatch(p -> reserved.contains(p)
                        || zone.bindings().stream().anyMatch(b -> b.markerArea().contains(p)))) continue;
                sources.add(target.withStandingArea(binding.standingArea(), policy));
            }
        }
        return ContainerTarget.distinct(sources);
    }

    /** Match saved classification rules without visiting sample or storage containers. */
    static Map<String, List<ContainerTarget>> classifiedSources(TaskExecutionContext context, ResourceReference ref) {
        var zone = context.categoryZones().get(ref.uuid());
        if (zone == null) throw new IllegalArgumentException("取货分类区不存在");
        var markers = new LinkedHashMap<BlockPosition, Set<String>>();
        var stock = context.workspace().warehouse();
        for (var segment : CategoryStandingSubregions.segments(zone, true)) {
            var binding = segment.binding();
            if (!ContainerContentsCategoryRule.ID.equals(binding.ruleId())) continue;
            var cached = context.categoryMarkerCache().contents(binding.id()).orElse(Map.of());
            var area = binding.markerArea();
            var region = new RegionDefinition(binding.id(), zone.name(), area.firstX(), area.firstY(),
                    area.firstZ(), area.secondX(), area.secondY(), area.secondZ());
            var scan = context.containerRegions().scanComplete(region,
                    ContainerContentsCategoryRule.CONTAINER_TYPES, 1_000_000);
            if (!scan.succeeded()) throw new IllegalStateException(scan.message());
            var excluded = segment.options() == null ? Set.of() : Set.copyOf(segment.options().excludedMarkerPositions());
            for (var sample : scan.containers()) {
                var position = sample.entrances().stream().filter(area::contains)
                        .filter(p -> !excluded.contains(p)).findFirst().orElse(null);
                if (position == null) continue;
                var ids = stock.recorded(sample).map(snapshot -> {
                    Set<String> contents = new LinkedHashSet<>();
                    snapshot.counts().keySet().forEach(key -> contents.add(ItemIdentity.base(key)));
                    return contents;
                }).orElseGet(() -> sample.entrances().stream().filter(cached::containsKey)
                        .map(cached::get).findFirst().orElse(Set.of()));
                markers.put(position, ids);
            }
        }
        var result = context.categoryZonesPort().resolve(zone, TemporaryContainerResolver.TYPES,
                1_000_000, markers, null, true);
        if (!result.succeeded()) throw new IllegalStateException("未找到对应分类箱，" + result.message());
        return result.categories();
    }

    StorageAutomationSettings taskStorage(TaskExecutionContext context) {
        var policy = context.workspace().cleanupPolicy();
        var empty = policy.emptyBoxWarehouse() == null
                ? policy.emptyBoxRefs().stream().map(ref -> taskPoint(context, ref))
                        .filter(Objects::nonNull).toList()
                : emptyBoxWarehouse(context).stream().flatMap(target -> target.entrances().stream())
                        .distinct().toList();
        var fallback = policy.packingPositionRef() == null ? null
                : taskPoint(context, policy.packingPositionRef());
        return new StorageAutomationSettings(false, List.of(), empty, fallback);
    }

    BlockPosition taskPoint(TaskExecutionContext context, String ref) {
        var point = context.coordinates().get(ResourceReference.parse(ref).uuid());
        if (!CacheLocations.inCurrentDimension(context, point)) {
            return null;
        }
        return new BlockPosition(point.x(), point.y(), point.z());
    }

    List<ContainerTarget> taskCleanupContainers(TaskExecutionContext context,
            StorageAutomationSettings configuration) {
        var ref = context.workspace().cleanupPolicy().destinationRef();
        if (ref == null) return List.of();
        var scan = CacheLocations.scan(context, ResourceReference.parse(ref),
                TemporaryContainerResolver.TYPES, 1_000_000, true);
        if (!scan.succeeded()) throw new IllegalStateException(scan.message());
        var reserved = configuration.emptyBoxContainers();
        return scan.containers().stream()
                .filter(target -> target.entrances().stream().noneMatch(reserved::contains)).toList();
    }

    List<ContainerTarget> partialBoxContainers(TaskExecutionContext context,
            StoragePolicy policy, StorageAutomationSettings configuration) {
        String encoded = policy.partialBoxDestinationRef();
        if (encoded == null) return List.of();
        var ref = dev.stowling.v2.model.ResourceReference.parse(encoded);
        List<BlockPosition> points = List.of();
        List<dev.stowling.v2.model.RegionDefinition> regions = List.of();
        if (ref.type() == dev.stowling.v2.model.ResourceType.COORDINATE) {
            points = List.of(partialBoxPoint(context, ref));
        } else {
            var region = context.regions().get(ref.uuid());
            if (region == null) throw new IllegalStateException("未满盒存放区域不存在");
            regions = List.of(region);
        }
        return resolve(points, regions, Set.copyOf(configuration.emptyBoxContainers()),
                "未满盒存放");
    }

    static BlockPosition partialBoxPoint(TaskExecutionContext context, ResourceReference ref) {
        var point = context.coordinates().get(ref.uuid());
        if (point == null) throw new IllegalStateException("未满盒存放坐标不存在");
        if (context.workspace().cleanupPolicy().storageExperiments().checkPartialBoxDimension()
                && !CacheLocations.inCurrentDimension(context, point)) {
            throw new IllegalStateException("未满盒存放点「" + point.name() + "」位于 " + point.dimension()
                    + "，与当前维度不符");
        }
        return new BlockPosition(point.x(), point.y(), point.z());
    }

    String robotWarehouseScope() {
        if (minecraft.level == null || minecraft.player == null) {
            throw new IllegalStateException("进入世界后才能使用机器人仓库");
        }
        String scope = MinecraftWorldScope.identify(minecraft);
        if (scope == null) {
            throw new IllegalStateException("无法识别当前世界的机器人仓库缓存");
        }
        return scope;
    }
}
