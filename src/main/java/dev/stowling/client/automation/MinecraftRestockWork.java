package dev.stowling.client.automation;

import dev.stowling.automation.*;
import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.modules.*;
import dev.stowling.v2.runtime.modules.CraftingExecutionRequest.Station;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.function.*;
import net.minecraft.client.Minecraft;

final class MinecraftRestockWork implements RestockWork {
    private final Minecraft client;
    private final TaskExecutionContext context;
    private final CraftRestockConfig config;
    private final ClassificationTransfers transfers;
    private final WarehouseModule warehouse;
    private final ShulkerOperationsPort boxes;
    private final BiFunction<ContainerTarget, AreaBounds, PlacementConstraints> placement;
    private final String dimension;
    private final List<CategoryZoneDefinition> zones = new ArrayList<>();
    private final Map<WorkstationType, Station> stations = new EnumMap<>(WorkstationType.class);
    private final Set<BlockPosition> targetPositions = new HashSet<>();
    private final Set<BlockPosition> supplyPositions = new HashSet<>();
    private Set<BlockPosition> protectedSupplyPositions = Set.of();
    private List<ResourceReference> sourceRanges = List.of();
    private List<ContainerTarget> fixedSources = List.of();

    MinecraftRestockWork(Minecraft client, TaskExecutionContext context, CraftRestockConfig config,
            MinecraftContainerModule containers, ShulkerOperationsPort boxes,
            BiFunction<ContainerTarget, AreaBounds, PlacementConstraints> placement) {
        this.client = client;
        this.context = context;
        this.config = config;
        this.boxes = boxes;
        this.placement = placement;
        this.transfers = new ClassificationTransfers(context, containers);
        this.warehouse = context.storageAutomation().warehouseManagement(context);
        dimension = client.level == null ? "" : client.level.dimension().identifier().toString();
    }

    public List<Target> targets() {
        var result = new ArrayList<Target>();
        for (var ref : config.targets()) {
            var zone = Objects.requireNonNull(context.categoryZones().get(ref.uuid()), "目标分类区不存在");
            zones.add(zone);
            var grouped = new LinkedHashMap<String,List<RestockTargets.Candidate>>();
            for (var c : RestockTargets.shortlist(context, List.of(zone), this::stackLimit)) {
                grouped.computeIfAbsent(c.item(), ignored -> new ArrayList<>()).add(c);
                targetPositions.addAll(c.target().entrances());
            }
            grouped.forEach((k, group) -> result.add(new Target(zone.id(), k, group.getFirst().limit(), group)));
            for (var binding : zone.bindings()) {
                var policy = binding.storagePolicy();
                if (policy != null && policy.partialBoxDestinationRef() != null)
                    scan(ResourceReference.parse(policy.partialBoxDestinationRef())).forEach(t -> targetPositions.addAll(t.entrances()));
            }
        }
        return result;
    }

    public String displayName(String itemId) {
        return RestockItemNames.displayName(client.getResourceManager(), itemId);
    }

    public int stackLimit(String key) { return context.foodConsumption().maxStackSize(ItemIdentity.base(key)); }

    private BlockPosition point(ResourceReference ref) {
        if (ref == null) return null;
        var p = context.coordinates().get(ref.uuid());
        if (p == null || !CacheLocations.inCurrentDimension(context, p))
            throw new IllegalStateException("工位或站位不在当前维度");
        return new BlockPosition(p.x(), p.y(), p.z());
    }

    private AreaBounds area(ResourceReference ref) {
        if (ref == null) return null;
        var r = Objects.requireNonNull(context.regions().get(ref.uuid()), "工作区不存在");
        return new AreaBounds(r.firstX(), r.firstY(), r.firstZ(), r.secondX(), r.secondY(), r.secondZ());
    }

    public Set<WorkstationType> stations() {
        stations.clear();
        if (config.workArea() != null) {
            var types = new WorldScanModule.Targets(Set.of("minecraft:crafting_table","minecraft:stonecutter"), Set.of(), false);
            var scan = new WorldScanModule(client).scan(dimension, area(config.workArea()), types).join();
            if (!scan.succeeded()) throw new IllegalStateException(scan.error());
            for (var hit : scan.blocks()) {
                var p = hit.position();
                stations.putIfAbsent(hit.type().equals("minecraft:crafting_table") ? WorkstationType.CRAFTING_TABLE
                        : WorkstationType.STONECUTTER, new Station(dimension, new BlockPosition(p.getX(), p.getY(), p.getZ())));
            }
        } else {
            findStation(WorkstationType.CRAFTING_TABLE, "minecraft:crafting_table", config.craftingTable(), config.craftingStand());
            findStation(WorkstationType.STONECUTTER, "minecraft:stonecutter", config.stonecutter(), config.stonecutterStand());
        }
        return stations.keySet();
    }

    private void findStation(WorkstationType type, String block, ResourceReference ref, ResourceReference stand) {
        if (ref == null) return;
        var position = point(ref);
        var scan = new WorldScanModule(client).scan(dimension, position, 0,
                new WorldScanModule.Targets(Set.of(block), Set.of(), false)).join();
        if (scan.succeeded() && !scan.blocks().isEmpty())
            stations.put(type, new Station(dimension, position, point(stand)));
    }

    private List<ContainerTarget> scan(ResourceReference ref) {
        var scan = CacheLocations.scan(context, ref, TemporaryContainerResolver.TYPES, 1_000_000, true);
        if (!scan.succeeded()) throw new IllegalStateException(scan.message());
        return scan.containers();
    }

    public <T> List<T> route(List<T> visits, Function<T, ContainerTarget> target) {
        return WarehouseRoute.order(context, visits, target);
    }

    public List<ContainerTarget> sources(List<ContainerTarget> supplies) {
        var refs = config.sources().stream().map(CraftRestockConfig.Source::ref).toList();
        var sources = RestockSources.resolve(context, refs, zones, supplies).stream()
                .filter(t -> Collections.disjoint(t.entrances(), targetPositions)).toList();
        sourceRanges = refs.stream().filter(ref -> ref.type() != ResourceType.CATEGORY_ZONE).toList();
        fixedSources = sourceRanges.size() == refs.size() ? List.of() : sources;
        return sources;
    }

    public List<ContainerTarget> fixedSources() { return fixedSources; }
    public Map<String,Integer> managedItems() { return context.workspace().managedItems(); }

    public List<ContainerTarget> supplies() {
        config.requireSources();
        var result = CacheLocations.scan(context, config.emptyBoxSource(), TemporaryContainerResolver.TYPES, 1_000_000, true);
        if (!result.succeeded()) throw new IllegalStateException("打包空盒来源：" + result.message());
        protectedSupplyPositions = protectedPositions(result.containers());
        var available = result.containers().stream()
                .filter(t -> Collections.disjoint(t.entrances(), protectedSupplyPositions)).toList();
        supplyPositions.clear();
        available.forEach(t -> supplyPositions.addAll(t.entrances()));
        return available;
    }

    private Set<BlockPosition> protectedPositions(List<ContainerTarget> bins) {
        var excluded = new HashSet<>(targetPositions);
        var bounds = new ArrayList<AreaBounds>();
        zones.forEach(zone -> zone.bindings().forEach(binding -> bounds.add(binding.storageArea())));
        for (var zone : context.categoryZones().values()) {
            if (zone.scan() != null && !context.navigation().isInDimension(zone.scan().dimension())) continue;
            for (var binding : zone.bindings()) {
                if (ContainerContentsCategoryRule.ID.equals(binding.ruleId())) bounds.add(binding.markerArea());
                context.categoryMarkerCache().contents(binding.id()).ifPresent(markers -> excluded.addAll(markers.keySet()));
            }
        }
        for (var bin : bins) {
            if (bin.entrances().stream().anyMatch(p -> bounds.stream().anyMatch(area -> area.contains(p))))
                excluded.addAll(bin.entrances());
        }
        return excluded;
    }

    public Optional<WarehouseModule.RangeTransfer> depositRange(Range destination, Map<String,Integer> items) {
        var refs = destination == Range.SOURCES ? sourceRanges : Optional.ofNullable(config.overflow()).stream().toList();
        if (refs.isEmpty()) return Optional.empty();
        var bins = warehouse.resolveRange(refs).stream().map(CacheLocations.Location::target).toList();
        var excluded = protectedPositions(bins);
        excluded.addAll(protectedSupplyPositions);
        var excludedLoans = Set.copyOf(excluded);
        excluded.addAll(supplyPositions);
        if (destination == Range.SOURCES) {
            // A shared chest must never receive loose cargo via its category alias.
            if (!fixedSources.isEmpty()) {
                var spatial = new HashSet<BlockPosition>();
                bins.forEach(t -> spatial.addAll(t.entrances()));
                fixedSources = fixedSources.stream().filter(t -> Collections.disjoint(t.entrances(), spatial)).toList();
            }
            if (bins.stream().allMatch(t -> !Collections.disjoint(t.entrances(), excluded))) return Optional.empty();
        }
        var area = area(config.boxPlacementArea() != null ? config.boxPlacementArea() : config.workArea());
        return Optional.of(warehouse.depositRange(new WarehouseModule.RangeDeposit(null, refs,
                Optional.ofNullable(config.emptyBoxSource()).stream().toList(), area, true, RegionStorageMode.NORMAL,
                false, false, items, excluded, excludedLoans)));
    }

    public boolean needsCheck(ContainerTarget target, String item) {
        var stock = context.workspace().warehouse();
        return stock.advice(target, item, false).due() || stock.recorded(target).isEmpty();
    }

    public Optional<RestockStock> reusable(ContainerTarget target) {
        if (context.workspace().warehouse().advice(target).due()) return Optional.empty();
        return recorded(target);
    }

    public void reportCache(List<ContainerTarget> targets, Set<BlockPosition> reused) {
        context.workspace().warehouse().reportCache(targets, reused, "缺料、消耗加快或明细不完整");
    }

    public Optional<RestockStock> recorded(ContainerTarget target) {
        return RestockStock.recorded(context.workspace().warehouse(), target);
    }

    public Function<ContainerTarget, Optional<ContainerStockSnapshot>> observationsFromNow() {
        return context.workspace().warehouse().observationsFromNow();
    }

    public TaskModuleExecutor inspect(List<ContainerTarget> targets, Consumer<Map<BlockPosition,RestockStock>> done) {
        var freshReads = context.workspace().warehouse().observationsFromNow();
        var read = warehouse.stocktakeBestEffort(targets);
        var counted = new TaskModuleExecutor() {
            public TaskModuleResult start() { return progress(read.start()); }
            public TaskModuleResult tick() { return progress(read.tick()); }
            public void requestStop() { read.requestStop(); }
            public void cancel() { read.cancel(); }
            private TaskModuleResult progress(TaskModuleResult r) {
                if (!ClassificationTransfers.pending(r)) return r;
                int processed = read.successfulCount() + read.failures().size();
                return new TaskModuleResult(r.state(), processed + "/" + targets.size() + " 箱",
                        r.unconfirmed(), r.unreachableTarget(), r.containerReceipt());
            }
        };
        return settled(counted, result -> {
            if (!result.unconfirmed().isEmpty()) return result;
            if (!read.cancelled() && result.state() != TaskModuleState.SUCCEEDED
                    && !read.hasFailures()) return result;
            var failed = new HashSet<BlockPosition>();
            read.failures().forEach(f -> failed.add(f.target().physicalPosition()));
            var fresh = new LinkedHashMap<BlockPosition,RestockStock>();
            for (var t : targets) if (!failed.contains(t.physicalPosition()))
                freshReads.apply(t).flatMap(RestockStock::from)
                        .ifPresent(s -> fresh.put(t.physicalPosition(), s));
            done.accept(fresh);
            return TaskModuleResult.succeeded("已完成现场盘点");
        });
    }

    public CraftingModule crafting() { return context.crafting(); }

    public RestockPacking.Plan plan(RestockTargets.Gap gap, RestockSources.Ledger stock, CraftingRecipeSnapshot book) {
        context.inventory().observe();
        var pack = context.inventory().backpackContents().orElseThrow(() -> new IllegalStateException("无法读取背包"));
        int workspace = pack.cargoFreeSlots() - (pack.hotbarFreeSlots() == 0 ? 1 : 0);
        if (!config.boxStages().isEmpty()) {
            int boxes = Math.ceilDiv(gap.wantedItems(), 27 * gap.stackLimit());
            if (boxes > 1) workspace = Math.min(workspace, pack.freeSlots() - boxes - 1);
        }
        if (workspace < 1) throw new IllegalStateException("主背包没有足够的制作和周转空间");
        return RestockPacking.plan(context.crafting(), book, stations.keySet(), gap, stock,
                RestockPacking.Space.from(pack, workspace), this::stackLimit);
    }

    public TaskModuleExecutor borrow(ContainerTarget source, String key) {
        return warehouse.withdrawBox(source, key);
    }
    public TaskModuleExecutor borrowBoxes(ContainerTarget source, Map<String,Integer> counts,
            Consumer<Map<String,Integer>> done) {
        var request = transfers.withdrawal(source, counts, WithdrawalPlacement.HOTBAR_FIRST);
        return settled(transfers.visit(request), result -> {
            done.accept(request.transferred());
            return result;
        });
    }
    public TaskModuleExecutor giveBack(ContainerTarget source, String key) { return warehouse.returnBox(source, key); }

    public TaskModuleExecutor supply(List<ContainerTarget> sources, int n, Consumer<Map<String,Integer>> done) {
        var account = context.workspace().inventoryAccount();
        var before = account.managedItems();
        var transfer = warehouse.forUse(WarehouseModule.ItemUse.PACKING).withdraw(sources,
                List.of(new WarehouseModule.Item("minecraft:shulker_box", n, 1)));
        return settled(transfer, r -> {
            var keys = new LinkedHashMap<String,Integer>();
            account.managedItems().forEach((key,count) -> {
                int gained = count - before.getOrDefault(key,0);
                if (ItemIdentity.isEmptyBox(key) && gained > 0) keys.put(key,gained);
            });
            done.accept(keys);
            return r;
        });
    }

    public TaskModuleExecutor place(String key, Consumer<PlacedBox> done) {
        return place(key, done, null);
    }

    public TaskModuleExecutor place(String key, Consumer<PlacedBox> done, Runnable noSite) {
        var anchor = packingAnchor();
        return place(key, anchor, area(config.boxPlacementArea() != null ? config.boxPlacementArea() : config.workArea()), done, noSite);
    }

    private ContainerTarget packingAnchor() {
        if (stations.isEmpty()) stations();
        if (!stations.isEmpty()) return new ContainerTarget(stations.values().iterator().next().position(), "station");
        // Ready products can be unpacked without a crafting station.
        var p = Objects.requireNonNull(client.player, "角色不可用").blockPosition();
        return new ContainerTarget(new BlockPosition(p.getX(), p.getY(), p.getZ()), "player");
    }

    public TaskModuleExecutor placeForMerge(String key, ContainerTarget storage, Consumer<PlacedBox> done, Runnable noSite) {
        if (storage != null) return place(key, storage, storage.storagePolicy().packingArea(), done, noSite);
        var anchor = packingAnchor();
        var stand = stations.values().stream().findFirst().map(Station::standing).orElse(anchor.position());
        var allowed = area(config.boxPlacementArea() != null ? config.boxPlacementArea() : config.workArea());
        if (allowed == null) allowed = PackingStandSearch.bounds(stand, 4, 2);
        return place(key, anchor, allowed, done, null);
    }

    public TaskModuleExecutor unpackNear(String key, ContainerTarget chest, Consumer<PlacedBox> done, Runnable noSite) {
        // Unconfigured sites are searched around the player's feet. Arrive on the correct floor first.
        return new WarehouseVisit(context.navigation(), chest, () -> placeForMerge(key, chest, done, noSite));
    }

    public TaskModuleExecutor placeNearChest(String key, ContainerTarget chest, Consumer<PlacedBox> done, Runnable noSite) {
        // Reaching the chest can leave the player on stairs or a different floor.
        return place(key, chest, PackingStandSearch.bounds(chest.position(), 4, 2), done, noSite);
    }

    public RestockPacking.Space haulSpace() {
        context.inventory().observe();
        var pack = context.inventory().backpackContents().orElseThrow(() -> new IllegalStateException("无法读取背包"));
        return pack.cargoFreeSlots() == 0 ? null : RestockPacking.Space.from(pack, 1);
    }

    public int freeBoxSlots() {
        context.inventory().observe();
        return context.inventory().backpackContents().orElseThrow(() -> new IllegalStateException("无法读取背包")).freeSlots();
    }

    public int pickupRoom(String key, int limit, int reserveBoxSlots) {
        context.inventory().observe();
        var pack = context.inventory().backpackContents().orElseThrow(() -> new IllegalStateException("无法读取背包"));
        int reserved = Math.max(0, reserveBoxSlots - pack.hotbarFreeSlots());
        if (reserved > pack.cargoFreeSlots()) return 0;
        return pack.cargoRemainingCapacity(key, limit) - reserved * limit;
    }

    private TaskModuleExecutor place(String key, ContainerTarget anchor, AreaBounds allowed,
            Consumer<PlacedBox> done, Runnable noSite) {
        var c = placement.apply(anchor, allowed);
        var reserved = new HashSet<>(c.forbiddenPositions());
        stations.values().forEach(s -> { reserved.add(s.position()); if (s.standing() != null) reserved.add(s.standing()); });
        var constraints = new PlacementConstraints(c.dimensionId(), c.anchor(), c.siteSearchScope(), c.area(),
                c.fallbackPolicy(), c.siteScoreOrder(), c.standBeforePlace(), c.requireSameLevelRecoveryStand(),
                c.avoidEntities(), c.avoidDroppedItems(), c.reselectOnPreClickInvalid(), c.reservedStandPositions(), reserved);
        return future(boxes.place(new PlaceRequest(context.workspace().inventoryAccount().ownerId(), PlacementMode.TEMPORARY,
                List.of(key), constraints)), r -> {
            r.placed().forEach(done);
            if (r.unconfirmed() != null) return TaskModuleResult.unconfirmed("放盒位置待核对 " + r.unconfirmed().target().position(), Map.of(key,1));
            if (noSite != null && r.status() == PlaceStatus.FAILED && r.placed().isEmpty()
                    && (r.reason() == PlacementFailure.NO_VALID_SITE || r.reason() == PlacementFailure.NO_REACHABLE_STAND)) {
                noSite.run();
                return TaskModuleResult.succeeded("当前位置没有可用盒位");
            }
            return r.status() == PlaceStatus.PLACED ? TaskModuleResult.succeeded("已放盒")
                    : TaskModuleResult.failed("放盒失败 " + r.reason());
        });
    }

    public TaskModuleExecutor recover(PlacedBox box, Consumer<RecoveredBox> done) {
        return future(boxes.recover(new RecoverRequest(List.of(box.handle()),true)), r -> {
            r.recoveredItems().forEach(done);
            return r.status() == RecoverStatus.ALL_RECOVERED ? TaskModuleResult.succeeded("已回收临时盒")
                    : TaskModuleResult.failed("临时盒回收未完成 " + box.target().position() + " " + r.status() + " " + r.reason());
        });
    }

    public TaskModuleExecutor take(ContainerTarget from, String key, int n, IntConsumer done) {
        var req = transfers.withdrawal(from, Map.of(key,n));
        return settled(transfers.visit(req), r -> {
            transfers.observe(req,r);
            done.accept(req.transferred().getOrDefault(key,0));
            return r;
        });
    }

    public TaskModuleExecutor depositInOrder(List<ContainerTarget> targets, String key, int n, IntConsumer done) {
        var transfer = transfers.deposit(targets, Map.of(key,n), (req,r) -> {});
        return settled(transfer, r -> { done.accept(transfer.confirmed().getOrDefault(key,0)); return r; });
    }

    public TaskModuleExecutor depositBoxes(ContainerTarget target, Map<String,Integer> counts, Consumer<Map<String,Integer>> done) {
        var transfer = transfers.deposit(List.of(target), counts, (req,r) -> {});
        return settled(transfer, r -> { done.accept(transfer.confirmed()); return r; });
    }

    public TaskModuleExecutor craft(CraftingRecipeSnapshot book, CraftingPlan plan, Consumer<CraftingExecutionResult> done) {
        var execution = context.crafting().start(new CraftingExecutionRequest(book, plan, stations, context.workspace().inventoryAccount()));
        return new TaskModuleExecutor() {
            boolean stopping;
            public TaskModuleResult start() { return tick(); }
            public TaskModuleResult tick() {
                var r = stopping ? execution.cancel() : execution.poll();
                if (r.state() == CraftingExecutionResult.State.PENDING)
                    return TaskModuleResult.running(craftProgress(plan, r.completedSteps(), MinecraftRestockWork.this::displayName));
                done.accept(r);
                if (r.unconfirmedCrafts() > 0 || !r.residues().isEmpty())
                    return TaskModuleResult.failed("制作数量或工位残留待核对：" + r.reason());
                if (r.state() == CraftingExecutionResult.State.SUCCEEDED
                        || stopping && r.state() == CraftingExecutionResult.State.CANCELLED)
                    return TaskModuleResult.succeeded(r.reason());
                return TaskModuleResult.failed(r.reason());
            }
            public void cancel() { stopping = true; }
        };
    }

    static String craftProgress(CraftingPlan plan, int completed, Function<String,String> displayName) {
        String target = displayName.apply(plan.targetKey());
        if (completed >= plan.steps().size()) return "正在合成" + target;
        String item = plan.steps().get(completed).resultPerCraft().itemKey();
        String message = item.equals(plan.targetKey()) ? "正在合成" + target
                : "正在合成" + displayName.apply(item) + "（用于制作" + target + "）";
        return plan.steps().size() == 1 ? message : message + " · 第 " + (completed + 1) + "/" + plan.steps().size() + " 步";
    }

    private static <T> TaskModuleExecutor future(CompletionStage<T> stage, Function<T,TaskModuleResult> done) {
        var future = stage.toCompletableFuture();
        return new TaskModuleExecutor() {
            public TaskModuleResult start() { return tick(); }
            public TaskModuleResult tick() { return future.isDone() ? done.apply(future.join()) : TaskModuleResult.running("等待潜影盒回执"); }
            public void cancel() {} // Let the in-flight place/recovery publish its final handle.
        };
    }

    static TaskModuleExecutor settled(TaskModuleExecutor action, Function<TaskModuleResult,TaskModuleResult> done) {
        return new TaskModuleExecutor() {
            private TaskModuleResult receive(TaskModuleResult r) { return ClassificationTransfers.pending(r) ? r : done.apply(r); }
            public TaskModuleResult start() { return receive(action.start()); }
            public TaskModuleResult tick() { return receive(action.tick()); }
            public void requestStop() { action.requestStop(); }
            public void cancel() { action.cancel(); }
        };
    }
}

