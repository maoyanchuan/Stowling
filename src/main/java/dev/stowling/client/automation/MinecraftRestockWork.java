package dev.stowling.client.automation;

import dev.stowling.automation.CategoryZoneResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.automation.TemporaryContainerResolver;
import dev.stowling.automation.WorkstationType;
import dev.stowling.client.automation.WarehouseStockOrder.Goal;
import dev.stowling.client.automation.WarehouseStockOrder.Request;
import dev.stowling.v2.model.CategoryStandingSubregions;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.modules.CacheLocations;
import dev.stowling.v2.runtime.modules.CraftingExecutionRequest;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.client.automation.WorldScanModule;
import java.util.*;
import java.util.function.BiFunction;
import net.minecraft.client.Minecraft;

/** Resolves saved task references and builds a generic warehouse order. */
final class MinecraftRestockWork {
    record Prepared(Request request, Map<Goal, UUID> zones, Map<String, String> itemNames,
            WarehouseStockOrder execution) {}

    private final Minecraft client;
    private final TaskExecutionContext context;
    private final MinecraftWarehouseManagement management;
    private final MinecraftContainerModule containers;
    private final ShulkerOperationsPort boxes;
    private final BiFunction<ContainerTarget, AreaBounds, ShulkerOperationsPort.PlacementConstraints> placement;
    private final String dimension;

    MinecraftRestockWork(Minecraft client, TaskExecutionContext context, CraftRestockConfig config,
            MinecraftWarehouseManagement management,
            MinecraftContainerModule containers, ShulkerOperationsPort boxes,
            BiFunction<ContainerTarget, AreaBounds, ShulkerOperationsPort.PlacementConstraints> placement) {
        this.client = client;
        this.context = context;
        this.management = management;
        this.containers = containers;
        this.boxes = boxes;
        this.placement = placement;
        dimension = client.level == null ? "" : client.level.dimension().identifier().toString();
    }

    Prepared prepare(CraftRestockConfig config) {
        var targetGroups = new LinkedHashMap<String, List<ContainerTarget>>();
        var targetZones = new LinkedHashMap<String, UUID>();
        for (var ref : config.targets()) {
            if (ref.type() == ResourceType.CATEGORY_ZONE) {
                var zone = Objects.requireNonNull(context.categoryZones().get(ref.uuid()), "目标分类区不存在");
                var result = resolveZone(zone);
                if (!result.succeeded()) throw new IllegalStateException(result.message());
                for (var entry : result.categories().entrySet()) {
                    targetGroups.computeIfAbsent(entry.getKey(), ignored -> new ArrayList<>())
                            .addAll(entry.getValue().stream().map(ContainerTarget::forClassificationStanding).toList());
                    targetZones.putIfAbsent(entry.getKey(), zone.id());
                }
            } else {
                for (var target : resolve(ref)) targetGroups.computeIfAbsent("", ignored -> new ArrayList<>()).add(target);
            }
        }
        if (targetGroups.isEmpty()) throw new IllegalStateException("没有可用的库存目标");
        var sources = new ArrayList<ContainerTarget>();
        for (var source : config.sources()) sources.addAll(resolve(source.ref()));
        sources = new ArrayList<>(ContainerTarget.distinct(sources));
        if (sources.isEmpty()) throw new IllegalStateException("没有可用的原料来源");
        var shells = config.emptyBoxSource() == null ? List.<ContainerTarget>of() : resolve(config.emptyBoxSource());
        var overflow = config.overflow() == null ? List.<ContainerTarget>of() : resolve(config.overflow());
        var returns = new ArrayList<ContainerTarget>(overflow);
        returns.addAll(sources);
        returns = new ArrayList<>(ContainerTarget.distinct(returns));
        var stations = stations(config);
        var worksite = stations.values().stream().findFirst()
                .map(s -> new ContainerTarget(s.position(), "crafting_table"))
                .orElseGet(sources::getFirst);

        var goals = new ArrayList<Goal>();
        var names = new LinkedHashMap<String, String>();
        for (var entry : targetGroups.entrySet()) {
            if (entry.getKey().isBlank()) continue;
            String item = entry.getKey();
            int stack = stackLimit(item);
            int full = Math.multiplyExact(27, stack);
            int ceiling = Math.multiplyExact(config.totalBoxes(), full);
            var stages = config.boxStages().stream().map(n -> Math.multiplyExact(n, full)).toList();
            int threshold = stages.isEmpty() ? ceiling : stages.getFirst();
            var destinations = ContainerTarget.distinct(entry.getValue());
            WarehouseProduction.Policy production = stations.isEmpty() ? null
                    : new WarehouseProduction.Policy(Math.multiplyExact(config.maxBoxes(), full),
                            (long) config.maxBoxes() * 27, (long) config.totalBoxes() * 27,
                            sources, stations, worksite, overflow, returns);
            var goal = new Goal(item, stack, threshold, ceiling, sources, destinations, production, stages);
            goals.add(goal);
            names.put(item, RestockItemNames.fallback(item));
        }
        if (goals.isEmpty()) throw new IllegalStateException("没有可用的库存目标");
        var request = new Request(goals, shells, returns, List.of(),
                config.refreshOnStart() ? WarehouseStockOrder.Refresh.ALL : WarehouseStockOrder.Refresh.ON_DEMAND,
                WarehouseStockOrder.Pause.AFTER_ACTION);
        var zoneMap = new LinkedHashMap<Goal, UUID>();
        for (var goal : goals) zoneMap.put(goal, targetZones.get(goal.item()));
        var execution = management.stockOrder(context, request, containers, boxes,
                target -> placement.apply(target, target.storagePolicy().packingArea()));
        return new Prepared(request, zoneMap, names, execution);
    }

    TaskModuleExecutor.FoodPausable create(UUID runId, CraftRestockConfig config,
            java.util.function.Consumer<CraftRestockResult> save) {
        var prepared = prepare(config);
        return new SavingExecution(prepared.execution(), runId, prepared, save);
    }

    private static final class SavingExecution implements TaskModuleExecutor.FoodPausable {
        private final WarehouseStockOrder delegate;
        private final UUID runId;
        private final Prepared prepared;
        private final java.util.function.Consumer<CraftRestockResult> save;
        private boolean saved;

        SavingExecution(WarehouseStockOrder delegate, UUID runId, Prepared prepared,
                java.util.function.Consumer<CraftRestockResult> save) {
            this.delegate = delegate;
            this.runId = runId;
            this.prepared = prepared;
            this.save = save;
        }

        public TaskModuleResult start() { return tick(); }
        public TaskModuleResult tick() {
            var result = delegate.tick();
            if (!saved && delegate.safeToStop()) {
                saved = true;
                save.accept(adapt(runId, delegate.summary(), prepared));
            }
            return result;
        }
        public void requestFoodPause() { delegate.requestYield(false); }
        public boolean pausedForFood() { return delegate.yielded(); }
        public void resumeAfterFood() { delegate.resumeTurn(); }
        public void cancel() { delegate.cancel(); }
        public boolean safeToStop() { return delegate.safeToStop(); }
    }

    private static CraftRestockResult adapt(UUID runId, WarehouseStockOrder.Summary summary,
            Prepared prepared) {
        var delivered = summary.deliveredItems();
        var boxes = summary.deliveredBoxes();
        var surplus = new LinkedHashMap<String, Integer>();
        var byproducts = new LinkedHashMap<String, Integer>();
        var sources = new LinkedHashMap<String, Integer>();
        for (var receipt : summary.receipts()) switch (receipt.flow()) {
            case SURPLUS -> add(surplus, receipt.items());
            case BYPRODUCT -> add(byproducts, receipt.items());
            case MATERIAL -> add(sources, receipt.items());
            default -> { }
        }
        var skipped = new ArrayList<CraftRestockResult.SkippedTarget>();
        var notes = new ArrayList<CraftRestockResult.TargetNote>();
        for (var entry : summary.skipped().entrySet())
            skipped.add(new CraftRestockResult.SkippedTarget(prepared.zones().get(entry.getKey()),
                    entry.getKey().item(), entry.getValue().name()));
        for (var goal : prepared.request().goals()) {
            int count = delivered.getOrDefault(goal.item(), 0);
            if (count > 0) notes.add(new CraftRestockResult.TargetNote(prepared.zones().get(goal),
                    goal.item(), "实际交付 " + count + " 件"));
        }
        String message = summary.outcome().name();
        return new CraftRestockResult(runId, System.currentTimeMillis(), message, boxes,
                summary.multiLevel(), summary.quotaReached(), summary.reusedSourceBoxes(),
                new CraftRestockResult.Destinations(delivered, Map.of(), surplus, Map.of(), sources),
                new CraftRestockResult.Destinations(Map.of(), Map.of(), Map.of(), Map.of(), byproducts),
                skipped, delivered, notes, prepared.itemNames());
    }

    private static void add(Map<String, Integer> into, Map<String, Integer> values) {
        values.forEach((key, value) -> into.merge(key, value, Math::addExact));
    }

    private CategoryZoneResult resolveZone(CategoryZoneDefinition zone) {
        var markers = new LinkedHashMap<dev.stowling.domain.BlockPosition, Set<String>>();
        for (var segment : CategoryStandingSubregions.segments(zone, true))
            context.categoryMarkerCache().contents(segment.binding().id()).ifPresent(markers::putAll);
        return context.categoryZonesPort().resolve(zone, TemporaryContainerResolver.TYPES,
                1_000_000, markers, null, true);
    }

    private List<ContainerTarget> resolve(ResourceReference ref) {
        if (ref.type() == ResourceType.CATEGORY_ZONE) {
            var zone = Objects.requireNonNull(context.categoryZones().get(ref.uuid()), "分类区不存在");
            var result = resolveZone(zone);
            if (!result.succeeded()) throw new IllegalStateException(result.message());
            return result.layout().stream().flatMap(e -> e.containers().stream()).toList();
        }
        return CacheLocations.resolve(context, ref).stream().map(CacheLocations.Location::target).toList();
    }

    private Map<WorkstationType, CraftingExecutionRequest.Station> stations(CraftRestockConfig config) {
        var result = new EnumMap<WorkstationType, CraftingExecutionRequest.Station>(WorkstationType.class);
        if (config.workArea() != null) {
            var scan = new WorldScanModule(client).scan(dimension, area(config.workArea()),
                    new WorldScanModule.Targets(Set.of("minecraft:crafting_table", "minecraft:stonecutter"), Set.of(), false)).join();
            if (!scan.succeeded()) throw new IllegalStateException(scan.error());
            for (var hit : scan.blocks()) {
                var type = hit.type().equals("minecraft:crafting_table")
                        ? WorkstationType.CRAFTING_TABLE : WorkstationType.STONECUTTER;
                result.putIfAbsent(type, new CraftingExecutionRequest.Station(dimension,
                        new dev.stowling.domain.BlockPosition(hit.position().getX(), hit.position().getY(), hit.position().getZ())));
            }
        } else {
            findStation(result, WorkstationType.CRAFTING_TABLE, "minecraft:crafting_table", config.craftingTable(), config.craftingStand());
            findStation(result, WorkstationType.STONECUTTER, "minecraft:stonecutter", config.stonecutter(), config.stonecutterStand());
        }
        return Map.copyOf(result);
    }

    private void findStation(Map<WorkstationType, CraftingExecutionRequest.Station> result, WorkstationType type,
            String block, ResourceReference ref, ResourceReference stand) {
        if (ref == null) return;
        var point = point(ref);
        var scan = new WorldScanModule(client).scan(dimension, point, 0,
                new WorldScanModule.Targets(Set.of(block), Set.of(), false)).join();
        if (scan.succeeded() && !scan.blocks().isEmpty())
            result.put(type, new CraftingExecutionRequest.Station(dimension, point,
                    stand == null ? null : point(stand)));
    }

    private dev.stowling.domain.BlockPosition point(ResourceReference ref) {
        var p = context.coordinates().get(ref.uuid());
        if (p == null || !CacheLocations.inCurrentDimension(context, p)) throw new IllegalStateException("工位不在当前维度");
        return new dev.stowling.domain.BlockPosition(p.x(), p.y(), p.z());
    }

    private AreaBounds area(ResourceReference ref) {
        var r = Objects.requireNonNull(context.regions().get(ref.uuid()), "工作区不存在");
        return new AreaBounds(r.firstX(), r.firstY(), r.firstZ(), r.secondX(), r.secondY(), r.secondZ());
    }

    private int stackLimit(String key) { return context.foodConsumption().maxStackSize(ItemIdentity.base(key)); }
}
