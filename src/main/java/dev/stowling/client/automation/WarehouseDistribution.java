package dev.stowling.client.automation;

import dev.stowling.automation.*;
import dev.stowling.automation.ShulkerOperationsPort.PlacementConstraints;
import dev.stowling.backpack.BackpackModule;
import dev.stowling.client.automation.WarehouseDepositQuery.Form;
import dev.stowling.client.automation.WarehouseDepositQuery.Load;
import dev.stowling.client.automation.WarehouseDepositQuery.Status;
import dev.stowling.client.automation.WarehouseStoragePlan.Bin;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;

import static dev.stowling.client.automation.ClassificationManifest.Kind.*;
import static dev.stowling.client.automation.WarehouseTrips.stand;

/** The active batch owns only confirmed cargo. The finite source lists never include returned overflow. */
final class WarehouseDistribution implements TaskModuleExecutor {
    record Order(Map<ContainerTarget, ClassificationManifest> source, ClassificationBatch backpack,
            WarehouseCatalog catalog, boolean preprocessSourceBoxes, Set<ContainerTarget> deferredReads,
            List<CacheLocations.Location> destinations) {}

    private final WarehouseStoragePlan allocations;
    private Map<String, WarehouseStoragePlan.Allocation> planned = Map.of();
    private BlockPosition approvedSupply;
    private final Set<ContainerTarget> failedReceivers = new HashSet<>();

    private enum Phase { LOADING, DELIVERING }
    private enum Stage { PRIMARY, OVERFLOW, UNMATCHED, RANGE }
    private record StagedCargo(ContainerTarget target, Map<String, Integer> items, Map<String, Integer> stockAfter) {}
    private static final StoragePolicy BOX_ONLY = new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null);
    private final Minecraft client;
    private final TaskExecutionContext context;
    private Order plan;
    private WarehouseCargo cargo;
    private final ClassificationTransfers moves;
    private final ResourceReference interruption;
    private final MinecraftContainerModule.Storage storage;
    private final LinkedHashMap<BlockPosition, StagedCargo> staged = new LinkedHashMap<>();
    private final MinecraftWarehouseManagement warehouses;
    private final WarehouseModule warehouse;
    private final ShulkerOperationsPort boxes;
    private final Function<ContainerTarget, PlacementConstraints> placement;
    private final WarehouseDeliveryPolicy routing;
    private final WarehouseDeliveryPolicy.Labels labels;
    private final Map<String, Integer> overflowProgress = new HashMap<>();
    private List<ContainerTarget> sources;
    private final Map<ResourceReference, List<ContainerTarget>> facilities = new LinkedHashMap<>();
    private final Map<ResourceReference, List<CacheLocations.Location>> ranges = new LinkedHashMap<>();
    private List<ContainerTarget> allowedShells;
    private final Set<BlockPosition> failedTargets = new HashSet<>();
    private final Set<BlockPosition> unreachableTargets = new HashSet<>();
    private final WarehouseDepositQuery deposits;
    private final Set<BlockPosition> failedPlacementTargets = new HashSet<>();
    private final Map<String, Integer> returned = new LinkedHashMap<>();
    private final Map<BlockPosition, Map<String, Integer>> leftInPlace = new HashMap<>();
    private final Map<BlockPosition, Map<String, Integer>> sourceRemainders = new LinkedHashMap<>();
    private final Set<BlockPosition> unverifiedSources = new LinkedHashSet<>();
    private final Set<ContainerTarget> failedBoxSources = new HashSet<>();
    private final Set<ContainerTarget> checkedSupplies = new HashSet<>();
    private final Map<String, Integer> stranded = new LinkedHashMap<>();
    private final Map<String, Map<String, Integer>> packedCredit = new HashMap<>();
    private final Map<String, Integer> rangeConfirmed = new LinkedHashMap<>();
    private final Map<BlockPosition, Map<String, Integer>> confirmedByContainer = new LinkedHashMap<>();
    // Keep exact surface keys for the next visit, independent of the unpacked cargo receipt.
    private final Map<BlockPosition, Map<String, Integer>> ownDeposits = new HashMap<>();
    private final Map<String, Integer> rangeRemaining = new LinkedHashMap<>();
    private final Map<String, Integer> rangeUnconfirmed = new LinkedHashMap<>();
    private boolean rangeFull;
    // Only the first eligible zone for each individual item competes for the next stop.
    private final Map<String, WarehouseCatalog.Route> continuing = new HashMap<>();
    private WarehouseTrips trips = new WarehouseTrips();
    private final Map<String, BlockPosition> supplies = new HashMap<>();
    private final Set<String> partialDeliveries = new HashSet<>();
    private TransportPlanner.Action delivery;
    private int confirmedDelivery;
    // A full box split over several trips is still supplying the current zone's loose slots.
    private final Set<String> splitRemainders = new HashSet<>();
    // Direct stops always come first, even on a trip carrying last trip's leftovers.
    private final Set<String> deferred = new LinkedHashSet<>();
    private final Set<String> carryOver = new HashSet<>();
    private final Set<String> forecastAttempts = new HashSet<>();
    private final Set<String> needsShell = new LinkedHashSet<>();
    private final Map<String, ArrayDeque<ContainerTarget>> collectedShells = new HashMap<>();
    private boolean refilled;
    private boolean returning;
    private final Map<String, String> rejected = new LinkedHashMap<>();
    private final Set<String> waitingForSpace = new HashSet<>();
    private TaskModuleExecutor active;
    private Consumer<TaskModuleResult> after;
    // Only the current read and its immediate, same-bin deposit may own this menu.
    private MinecraftStorageSession menu;
    private ContainerTarget inspectedBin;
    private TaskModuleResult terminal;
    private boolean yieldRequested, paused, worked;
    private final Map<ContainerTarget, Optional<Map<String, Integer>>> pausedStock = new HashMap<>();
    private Function<ContainerTarget, Optional<ContainerStockSnapshot>> pauseReads;
    private final Set<ContainerTarget> deferredReads = new HashSet<>();

    boolean confirmedDuringPause(ContainerTarget target) {
        return pauseReads != null && pauseReads.apply(target).isPresent()
                && !staged.containsKey(target.physicalPosition()) && !leftInPlace.containsKey(target.physicalPosition());
    }
    void requestYield() { yieldRequested = true; }
    boolean yielded() { return paused; }
    boolean sourcesChangedDuringPause() {
        var stock = context.workspace().warehouse();
        return pausedStock.entrySet().stream().anyMatch(e -> !stock.contents(e.getKey()).equals(e.getValue()));
    }

    private void pause() {
        var stock = context.workspace().warehouse();
        pauseReads = stock.observationsFromNow();
        for (var source : sources) pausedStock.put(source, stock.contents(source));
        paused = true;
    }

    void resumeTurn() {
        trips = new WarehouseTrips();
        partialDeliveries.clear();
        supplies.clear();
        paused = yieldRequested = worked = false;
        pausedStock.clear();
        claimBatch = true;
        failedTargets.clear();
        unreachableTargets.clear();
        failedBoxSources.clear();
        failedReceivers.clear();
        approvedSupply = null;
        checkedSupplies.clear();
        facilities.clear();
        ranges.clear();
        allowedShells = null;
        needsShell.clear();
        collectedShells.clear();
        refilled = false;
        lastSource = null;
    }

    private Phase phase = Phase.LOADING;
    private boolean stopping, taking, claimBatch = true;
    private long delivered;
    private long reported;
    private int anomalies;
    private int retainedEmpty;
    private String status;
    private String key;
    private WarehouseCatalog.Route route;
    private Stage stage;
    private int overflowIndex;
    private RegionStorageMode regionMode = RegionStorageMode.NORMAL;
    private List<CacheLocations.Location> orderedBins = List.of();
    private int segmentStart, segmentEnd;
    private Function<CacheLocations.Location, RegionStorageMode> segmentMode;
    private boolean partialsFirst;
    private boolean shellsFirst;
    private String packingFailure;
    private List<ContainerTarget> destinations = List.of();
    private int destination;
    private boolean reachable, accessFailed, unverifiedSpace;
    private ContainerTarget lastSource;
    private ContainerTarget borrowedFrom;
    private String borrowedKey;
    private boolean borrowedSourceShell;

    WarehouseDistribution(Minecraft client, TaskExecutionContext context, Order plan,
            WarehouseDeliveryPolicy routing, MinecraftWarehouseManagement warehouses, MinecraftContainerModule containers,
            ShulkerOperationsPort boxes, Function<ContainerTarget, PlacementConstraints> placement, Set<BlockPosition> skipped) {
        labels = routing.labels();
        status = "准备背包" + labels.operation() + "批次";
        this.client = client;
        this.context = context;
        this.routing = routing;
        this.interruption = routing.pause().destination();
        // Distribution settles delivered units itself, including the contents of intact boxes.
        storage = warehouses.storage(context, containers, false);
        this.warehouses = warehouses;
        this.boxes = boxes;
        this.placement = placement;
        warehouse = context.storageAutomation().warehouseManagement(context);
        deposits = new WarehouseDepositQuery(context.workspace().warehouse());
        allocations = new WarehouseStoragePlan(deposits, ref -> facility(ResourceReference.parse(ref))
                .stream().filter(bin -> !failedReceivers.contains(bin)).toList());
        moves = new ClassificationTransfers(context, containers);
        applyStocktake(plan, skipped);
        if (routing.range() != null) {
            if (requireEmptyContainers()) {
                routing.range().priorOwnDeposits().forEach((position, counts) ->
                        ownDeposits.put(position, new HashMap<>(counts)));
            }
            var items = routing.range().items();
            if (items != null) rangeRemaining.putAll(items);
            else {
                rangeRemaining.putAll(routing.includeUnlocked() ? plan.backpack().items() : backpack());
                cargo.sources.values().forEach(counts -> counts.forEach((item, count) ->
                        rangeRemaining.merge(item, count, Math::addExact)));
                if (!depositShells()) rangeRemaining.keySet().removeIf(ItemIdentity::isEmptyBox);
            }
        }
    }

    WarehouseModule.Quantities quantities() {
        return new WarehouseModule.Quantities(rangeConfirmed, rangeRemaining, rangeUnconfirmed);
    }

    Map<BlockPosition, Map<String, Integer>> confirmedByContainer() {
        return snapshotByContainer(confirmedByContainer);
    }

    Map<BlockPosition, Map<String, Integer>> ownDeposits() {
        return snapshotByContainer(ownDeposits);
    }

    private static Map<BlockPosition, Map<String, Integer>> snapshotByContainer(
            Map<BlockPosition, Map<String, Integer>> counts) {
        var snapshot = new LinkedHashMap<BlockPosition, Map<String, Integer>>();
        counts.forEach((position, items) -> {
            if (!items.isEmpty()) snapshot.put(position, Map.copyOf(items));
        });
        return Collections.unmodifiableMap(snapshot);
    }

    private boolean requireEmptyContainers() {
        return routing.range() != null && routing.range().requireEmptyContainers();
    }

    boolean rangeFull() { return rangeFull; }

    // Freeze the receipt before later deliveries can replace this round's slot observations.
    private boolean confirmedRangeFull() {
        boolean checked = false;
        for (var location : plan.destinations()) {
            var target = location.target();
            if (unreachableTargets.contains(target.physicalPosition())) continue;
            var stock = deposits.snapshot(target);
            if (stock == null || stock.occupiedSlots() != stock.slots()) return false;
            if (rangeMode(location) == RegionStorageMode.NORMAL) {
                if (stock.stacks().stream().anyMatch(stack -> stack.getCount() < stack.getMaxStackSize()))
                    return false;
            } else if (stock.counts().keySet().stream().anyMatch(item ->
                    ItemIdentity.isBox(item) && !stock.fullBoxKeys().contains(item))) {
                return false;
            }
            checked = true;
        }
        return checked;
    }

    private boolean depositShells() {
        return routing.range() != null && routing.range().depositRemainingEmptyBoxes();
    }

    private boolean selectedCargo() {
        return routing.range() != null && routing.range().items() != null;
    }

    void applyStocktake(Order plan, Set<BlockPosition> skipped) {
        this.plan = plan;
        deferredReads.clear();
        deferredReads.addAll(plan.deferredReads());
        cargo = new WarehouseCargo(context, plan);
        cargo.observeBackpack(client, plan.backpack());
        sources = List.copyOf(cargo.sources.keySet());
        anomalies += skipped.size();
        unverifiedSources.addAll(skipped);
        cargo.sources.forEach((target, counts) -> {
            target.entrances().forEach(unverifiedSources::remove);
            // A different region or warehouse can include a source chest. Reclaim its deposit only once.
            var batch = staged.get(target.physicalPosition());
            if (batch != null) batch.items().forEach((item, n) ->
                    counts.computeIfPresent(item, (k, total) -> Math.max(0, total - n)));
            // Returned goods and retained shells are visible again. Only take the excess.
            var excluded = leftInPlace.get(target.physicalPosition());
            if (excluded == null) return;
            excluded.replaceAll((item, n) -> Math.min(n, counts.getOrDefault(item, 0)));
            excluded.forEach((item, n) -> counts.computeIfPresent(item, (k, total) -> total - n));
        });
    }

    public TaskModuleResult start() { return tick(); }

    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (active != null) {
            var result = tickAction();
            if (ClassificationTransfers.pending(result)) return result;
            var completed = after;
            active = null;
            after = null;
            taking = false;
            if (!result.unconfirmed().isEmpty()) {
                trips.uncertain();
                return finish(status + "，" + result.message(), result.unconfirmed(), true);
            }
            completed.accept(result);
        } else if (!stopping && !paused && !staged.isEmpty()) {
            reclaim(staged.firstEntry().getValue());
        } else if (stage != null) {
            deliver();
        } else {
            next();
        }
        if (paused) return TaskModuleResult.waiting("本批" + labels.operation() + "和收盒已完成，等待继续");
        return terminal == null ? TaskModuleResult.running(status) : terminal;
    }

    private void run(TaskModuleExecutor action, boolean acquisition, Consumer<TaskModuleResult> done) {
        worked = true;
        active = action;
        after = done;
        taking = acquisition;
    }

    private TaskModuleResult tickAction() {
        try {
            var result = active.tick();
            // Uncertain receipts stop the round before its normal completion callback.
            if (!result.unconfirmed().isEmpty()) closeMenu();
            return result;
        } catch (RuntimeException error) {
            closeMenu();
            throw error;
        }
    }

    private void closeMenu() {
        if (menu != null) menu.close();
        menu = null;
        inspectedBin = null;
    }

    private Map<String, Integer> backpack() {
        var contents = context.inventory().backpackContents().orElseThrow(() -> new IllegalStateException("等待完整背包栏位"));
        var available = new LinkedHashMap<>(contents.availableFrom(context.workspace().managedItems()));
        stranded.forEach((item, n) -> available.computeIfPresent(item, (k, count) -> Math.max(0, count - n)));
        if (selectedCargo()) {
            available.replaceAll((item, count) -> {
                if (ItemIdentity.isEmptyBox(item)) return count;
                int limit = rangeRemaining.getOrDefault(item, 0);
                if (packedCredit.containsKey(item)) limit++;
                for (var packed : packedCredit.values()) limit -= packed.getOrDefault(item, 0);
                return Math.min(count, Math.max(0, limit));
            });
        }
        available.values().removeIf(n -> n == 0);
        return available;
    }

    private void refresh(boolean claim) {
        boolean acquire = claim && routing.includeUnlocked();
        var batch = acquire && !selectedCargo() ? ClassificationBatch.claim(context) : ClassificationBatch.inspect(context);
        if (acquire && selectedCargo() && !rangeRemaining.isEmpty()) {
            var filter = new LinkedHashSet<>(rangeRemaining.keySet());
            if (plan.destinations().stream().anyMatch(bin -> rangeMode(bin) != RegionStorageMode.NORMAL))
                batch.items().keySet().stream().filter(ItemIdentity::isEmptyBox).forEach(filter::add);
            var account = context.workspace().inventoryAccount();
            account.beginCollection(filter);
            context.inventory().claimUnexpected(account, filter);
        }
        cargo.observeBackpack(client, batch);
    }

    private void reportDelivery() {
        if (delivered > reported) {
            dev.stowling.v2.runtime.TaskTrace.milestone("本批已" + labels.operation() + "入库 " + (delivered - reported) + " 件");
            reported = delivered;
        }
    }

    private void next() {
        approvedSupply = null;
        if (delivery != null) {
            // A borrowed, split or exchanged box can change identity. Only an actual
            // deposit of the offered item counts as a transport receipt.
            if (confirmedDelivery > 0) {
                trips.confirm(confirmedDelivery);
                if (confirmedDelivery < delivery.count()) partialDeliveries.add(delivery.id());
                else partialDeliveries.remove(delivery.id());
            }
            delivery = null;
        }
        boolean atBoundary = claimBatch && worked && !carryOver.isEmpty();
        refresh(!stopping && (claimBatch || !yieldRequested && !waitingForSpace.isEmpty()));
        claimBatch = false;
        var carried = backpack();
        partialDeliveries.retainAll(carried.keySet());
        overflowProgress.keySet().retainAll(carried.keySet());
        packedCredit.keySet().retainAll(carried.keySet());
        var pack = context.inventory().backpackContents().orElseThrow();
        splitRemainders.retainAll(carried.keySet());
        if (pack.freeSlots() > 0) {
            waitingForSpace.removeIf(item -> !carried.containsKey(item)
                    || !fullOrSplitBox(item) || unpackCapacity(cargo.identity(item), pack) > 0);
        }
        boolean hasCargo = carried.keySet().stream().anyMatch(k -> cargo.identity(k).kind() != EMPTY_BOX);
        if (atBoundary && yieldRequested && !stopping && hasCargo) {
            endDeliveryPass(carried);
            return;
        }
        if (yieldRequested && !stopping && hasCargo) phase = Phase.DELIVERING;
        if (phase == Phase.DELIVERING && hasCargo) {
            if (prepareCarriedBoxes(carried, pack) || beginDelivery(carried.keySet())) return;
            endDeliveryPass(carried);
            return;
        }
        if (!hasCargo) {
            reportDelivery();
            continuing.clear();
            deferred.clear();
            supplies.clear();
            returning = false;
            needsShell.clear();
            forecastAttempts.clear();
            if (routing.range() == null) collectedShells.clear();
            checkedSupplies.clear();
            refilled = false;
            waitingForSpace.clear();
            if (phase == Phase.DELIVERING) carryOver.clear();
        }
        if (stopping) {
            if (carried.isEmpty()) finish(labels.operation() + "已停止", Map.of(), !stranded.isEmpty());
            else if (phase == Phase.LOADING && routing.pause().stageOnStop()) stageInterruption(carried);
            else returnCargo(carried, phase == Phase.LOADING ? "送货前停止" : "停止" + labels.operation() + "，退回空盒");
            return;
        }
        if (yieldRequested && worked) {
            if (!carried.isEmpty()) {
                settleEmpty(carried);
                return;
            }
            phase = Phase.LOADING;
            pause();
            return;
        }
        if (phase == Phase.DELIVERING) {
            phase = Phase.LOADING;
            claimBatch = true;
            return;
        }
        load(carried, hasCargo);
    }

    private boolean deferDelivery() {
        if (returning || packedCredit.containsKey(key)) return false;
        deferred.add(key);
        stage = null;
        status = "先送完本趟能直接入箱的货物，稍后处理 " + key;
        return true;
    }

    private boolean readyThisPass(String item) {
        return !deferred.contains(item) && !waitingForSpace.contains(item) && !rejected.containsKey(item);
    }

    private void endDeliveryPass(Map<String, Integer> carried) {
        // Once a balance has had a chance to combine with a fresh load, settle it on
        // this return trip. Newly deferred items can still share the next load.
        deferred.retainAll(carried.keySet());
        if (!deferred.isEmpty() && (stopping || !returning && !yieldRequested)) {
            boolean lastLoad = stopping || !hasPendingCargo() || !shouldRefill(carried);
            boolean due = deferred.removeIf(item -> lastLoad || carryOver.contains(item));
            if (due) {
                returning = true;
                status = "本趟直送完成，处理合并后的余货";
                return;
            }
        }
        if (!rejected.isEmpty()) {
            var items = new LinkedHashMap<String, Integer>();
            rejected.keySet().forEach(item -> {
                if (carried.containsKey(item)) items.put(item, carried.get(item));
            });
            String reason = String.join("，", new LinkedHashSet<>(rejected.values()));
            rejected.clear();
            if (!items.isEmpty()) {
                returnCargo(items, reason);
                return;
            }
        }
        reportDelivery();
        returning = false;
        refilled = false;
        carryOver.clear();
        carried.keySet().stream().filter(k -> cargo.identity(k).kind() != EMPTY_BOX).forEach(carryOver::add);
        continuing.clear();
        if (yieldRequested && !stopping) {
            stageInterruption(carried);
            return;
        }
        if (deferred.isEmpty()) {
            var shells = new LinkedHashMap<>(carried);
            shells.keySet().removeIf(k -> cargo.identity(k).kind() != EMPTY_BOX);
            if (!shells.isEmpty() && !stopping) {
                stageEmptyShells(shells);
                return;
            }
            stopWithCargo(waitingForSpace.stream().anyMatch(this::fullOrSplitBox)
                    ? "没有能先送出的货物，请腾出主背包空间用于拆盒和收盒"
                    : "背包没有借盒空间，也没有能先送出的货物，请腾出一格");
            return;
        }
        deferred.clear();
        if (!stopping) {
            phase = Phase.LOADING;
            claimBatch = true;
            status = "本批直送完成，合并余货和下一批";
        }
    }

    private void stageInterruption(Map<String, Integer> carried) {
        var targets = sources;
        if (interruption != null) {
            var scan = CacheLocations.scan(context, interruption, TemporaryContainerResolver.TYPES, 1_000_000, true);
            if (!scan.succeeded() || scan.containers().isEmpty()) {
                stopWithCargo("中断存放位置无法暂存余货，" + (scan.succeeded() ? "没有可用容器" : scan.message()));
                return;
            }
            targets = scan.containers();
        }
        status = stopping ? "暂存本批余货，准备停止" : "暂存本批余货，准备让位";
        var handoff = moves.deposit(targets, carried, (request, result) -> {
            if (result.state() == TaskModuleState.FAILED) anomaly(request.target(), "中断暂存", result.message());
            if (stopping || request.transferred().isEmpty() || !result.unconfirmed().isEmpty()) return;
            if (interruption == null) {
                // A meal can resume this very manifest without a new stocktake.
                request.transferred().forEach((item, count) -> cargo.sources
                        .computeIfAbsent(request.target(), ignored -> new LinkedHashMap<>())
                        .merge(item, count, Math::addExact));
            } else rememberStagedCargo(request);
        });
        run(handoff, false, result -> {
            if (!handoff.remaining().isEmpty()) {
                stopWithCargo(interruption == null ? labels.source() + "无法暂存全部余货，无法让位"
                        : "中断存放位置无法暂存全部余货，请核对 " + handoff.remaining());
                return;
            }
            deferred.clear();
            waitingForSpace.clear();
            phase = Phase.LOADING;
            if (!stopping) pause();
            else finish(labels.operation() + "已停止，本批余货已暂存 " + handoff.confirmed(), Map.of(), !stranded.isEmpty());
        });
    }

    private void rememberStagedCargo(MinecraftContainerModule.StorageRequest request) {
        var target = request.target();
        var items = request.transferred();
        var stock = request.hasFinalObservation()
                ? context.workspace().warehouse().contents(target).orElse(Map.of()) : Map.<String, Integer>of();
        var totals = new LinkedHashMap<String, Integer>();
        for (var item : items.entrySet()) {
            int count = stock.getOrDefault(item.getKey(), 0);
            if (count < item.getValue()) {
                finish("无法核对暂存后的库存，请检查 " + target.position(), Map.of(), true);
                return;
            }
            totals.put(item.getKey(), count);
        }
        staged.put(target.physicalPosition(), new StagedCargo(target, items, totals));
    }

    private void reclaim(StagedCargo batch) {
        status = "取回暂存余货 " + batch.target().position();
        var request = storage.collect(batch.target(), contents -> {
            // Check the same keys before moving anything, even when old stock alone could fill the order.
            var current = CacheSnapshot.from(contents).counts();
            for (var item : batch.items().keySet()) {
                if (current.getOrDefault(item, 0) < batch.stockAfter().get(item)) return Map.of();
            }
            return batch.items();
        });
        run(moves.visit(request), true, result -> {
            if (stopping) return;
            if (result.state() != TaskModuleState.SUCCEEDED || !request.transferred().equals(batch.items())) {
                finish(status + "失败，请核对，应取 " + batch.items() + "，实收 " + request.transferred()
                        + "，" + result.message(), Map.of(), true);
                return;
            }
            staged.pollFirstEntry();
        });
    }

    private void load(Map<String, Integer> carried, boolean hasCargo) {
        var pack = context.inventory().backpackContents().orElseThrow();
        if (plan.preprocessSourceBoxes() && loadByMaterial(carried, pack)) return;
        if (prepareCarriedBoxes(carried, pack)) return;

        var options = new LinkedHashMap<ContainerTarget, Map<String, Integer>>();
        var unpack = new LinkedHashMap<ContainerTarget, String>();
        boolean combineBoxes = hasCargo && (!carryOver.isEmpty()
                || carried.keySet().stream().noneMatch(k -> cargo.identity(k).kind() == LOOSE));
        for (var source : cargo.sources.entrySet()) {
            for (var item : source.getValue().entrySet()) {
                var entry = cargo.identity(item.getKey());
                int wanted = sourceAmount(entry.key(), item.getValue(), carried);
                if (wanted <= 0) continue;
                if (entry.kind() == FULL_BOX && surveyQuota(itemRoute(entry).targets())) return;
                if (unpackLimit(entry) > 0) {
                    if (!hasCargo && pack.cargoFreeSlots() > operationSlots(pack)
                            || combineBoxes && fitsAlongsideCargo(entry, pack)) {
                        unpack.putIfAbsent(source.getKey(), entry.key());
                    }
                } else {
                    options.computeIfAbsent(source.getKey(), ignored -> new LinkedHashMap<>())
                            .put(entry.key(), wanted);
                }
            }
        }
        var pickup = planLoad(options, carried, pack, !carryOver.isEmpty() && !refilled);
        if (pickup != null) {
            takePlanned(pickup, options.get(pickup.target()), carried, pack);
        } else if (!unpack.isEmpty()) {
            var source = WarehouseTrips.first(here(), unpack.keySet());
            fetch(source, Map.of(unpack.get(source), 1), WithdrawalPlacement.CARGO);
        } else if (hasCargo) {
            if (!beginDelivery(carried.keySet())) endDeliveryPass(carried);
        } else if (depositShells() && !cargoShells(carried).isEmpty()) settleEmpty(carried);
        else if (hasPendingCargo() && !carried.isEmpty()) stageEmptyShells(carried);
        else if (hasPendingCargo()) finish("背包没有足够的可用空间装货或操作潜影盒", Map.of(), true);
        else settleEmpty(carried);
    }

    private boolean shouldRefill(Map<String, Integer> carried) {
        if (deferred.stream().allMatch(carryOver::contains)) return false;
        var pack = context.inventory().backpackContents().orElseThrow();
        var remaining = new LinkedHashMap<>(carried);
        remaining.keySet().retainAll(deferred);
        return planLoad(cargo.sources, remaining, pack, true) != null;
    }

    private BlockPosition here() {
        var p = client.player.position();
        if (p == null) return stand(sourceSite());
        return new BlockPosition((int) Math.floor(p.x), (int) Math.floor(p.y), (int) Math.floor(p.z));
    }

    private BlockPosition destinationOf(String item) {
        var entry = cargo.identity(item);
        if (routing.range() != null) {
            var bin = firstAvailable(plan.destinations(), this::rangeMode, entry, Stage.RANGE);
            return stand(bin == null ? anchor() : bin);
        }
        var path = itemRoute(entry);
        if (path.targets().isEmpty() && !overflowProgress.containsKey(item)) {
            var target = routing.unmatched();
            var bin = target == null ? null : firstAvailable(target, entry, Stage.UNMATCHED);
            return stand(bin == null ? anchor() : bin);
        }
        if (!overflowProgress.containsKey(item)) {
            for (var zone = path; zone != null; zone = zone.next()) {
                for (var target : zone.targets()) {
                    if (!failedTargets.contains(target.physicalPosition())
                            && deposits.query(target, target.storagePolicy(), loadFor(entry, true)) != Status.FULL) {
                        return stand(target);
                    }
                }
            }
        }
        var fallback = routing.fallbacks(path);
        for (int i = overflowProgress.getOrDefault(item, 0); i < fallback.size(); i++) {
            var bin = firstAvailable(fallback.get(i), entry, Stage.OVERFLOW);
            if (bin != null) return stand(bin);
        }
        return stand(anchor());
    }

    private ContainerTarget firstAvailable(WarehouseDeliveryPolicy.Target target, ClassificationManifest.Entry entry,
            Stage next) {
        return firstAvailable(range(target.ref()), target::modeFor, entry, next);
    }

    private RegionStorageMode rangeMode(CacheLocations.Location location) {
        return location.effectiveStorageMode().orElse(routing.range().defaultMode());
    }

    private ContainerTarget firstAvailable(List<CacheLocations.Location> range,
            Function<CacheLocations.Location, RegionStorageMode> modeFor,
            ClassificationManifest.Entry entry, Stage next) {
        for (var location : range) {
            var mode = modeFor.apply(location);
            var bin = location.target();
            if (failedTargets.contains(bin.physicalPosition()) || mode == RegionStorageMode.BOX_PURE
                    && entry.kind() == MIXED_BOX) continue;
            if (remainderAvailability(bin, entry, next, mode) != Status.FULL) return bin;
        }
        return null;
    }

    // Rebuild from the whole offered manifest. Even shipments from different source
    // chests must compete for the same remaining space at a destination.
    private TransportPlanner.Action schedule(BlockPosition from, BackpackModule.Contents pack,
            List<TransportPlanner.Cargo> goods) {
        var requests = new ArrayList<WarehouseStoragePlan.Request>();
        for (var shipment : goods) {
            var entry = cargo.identity(shipment.id());
            var path = itemRoute(entry);
            if (path.targets().isEmpty() || overflowProgress.containsKey(entry.key())) continue;
            var groups = path.availableGroups(failedTargets);
            if (groups.isEmpty()) continue;
            long units = shipment.carried() + shipment.sources().values().stream().mapToLong(Integer::longValue).sum();
            var load = loadFor(entry, true);
            if (load.form() == Form.FULL_BOX || load.form() == Form.PARTIAL_BOX)
                units *= entry.contents().get(load.item());
            if (units > 0) requests.add(new WarehouseStoragePlan.Request(entry.key(), load,
                    (int) Math.min(Integer.MAX_VALUE, units), groups.getFirst(), groups.subList(1, groups.size())));
        }
        planned = allocations.plan(requests);
        var handling = new LinkedHashMap<String, TransportPlanner.Handling>();
        var routed = new ArrayList<TransportPlanner.Cargo>();
        for (var shipment : goods) {
            var item = shipment.id();
            var entry = cargo.identity(item);
            var allocation = planned.get(item);
            var destination = shipment.destination();
            var supply = shipment.supply();
            int cycles = 0, openings = 1;
            var visits = new ArrayList<BlockPosition>();
            if (allocation != null) {
                var first = allocation.first();
                if (first.target() != null) destination = stand(first.target());
                // Never pre-empt a required inspection on the strength of history.
                if (first.kind() == WarehouseStoragePlan.Kind.CHECK && supply != null
                        && !needsShell.contains(item)) supply = destination;
                if (first.pickup() != null && (supply != null || !shipment.sources().isEmpty()))
                    supply = stand(first.pickup());
                if (first.kind() == WarehouseStoragePlan.Kind.PACK && supply == null
                        && !shipment.sources().isEmpty() && pack.boxes().stream()
                                .noneMatch(b -> !b.locked() && ItemIdentity.isEmptyBox(b.key()))) {
                    var options = List.copyOf(sourceShells().keySet());
                    var origin = TransportPlanner.supplyStop(from, options.isEmpty() ? shellBins() : options,
                            WarehouseTrips::stand, null, List.of(destination), 1);
                    if (origin != null) supply = stand(origin);
                }
                for (var step : allocation.steps()) {
                    if (step.target() == null) continue;
                    if (step != first) {
                        if (step.pickup() != null) visits.add(stand(step.pickup()));
                        visits.add(stand(step.target()));
                        openings++;
                    }
                    cycles += switch (step.kind()) {
                        case PACK -> step.shells();
                        case UNPACK, MERGE -> 1;
                        default -> 0;
                    };
                }
            }
            int workSlots = needsPackingSlot(item) || supply != null || cycles > 0 ? 1 : 0;
            handling.put(item, new TransportPlanner.Handling(stackSlack(pack, entry), workSlots,
                    openings, cycles, visits));
            routed.add(new TransportPlanner.Cargo(item, shipment.stackSize(), shipment.carried(),
                    shipment.sources(), destination, supply));
        }
        // A check has no confirmed yield. Keep such arrivals on the rolling preview
        // until the first real read, without comparing fictitious completed journeys.
        boolean uncertain = !planned.isEmpty() && planned.values().stream().allMatch(a ->
                a.first().kind() == WarehouseStoragePlan.Kind.CHECK);
        return trips.next(from, pack, routed, uncertain ? Map.of() : handling);
    }

    private record Pickup(TransportPlanner.Action action, ContainerTarget target) {}

    private Pickup planLoad(Map<ContainerTarget, Map<String, Integer>> options,
            Map<String, Integer> carried, BackpackModule.Contents pack, boolean refill) {
        var from = here();
        var stands = new LinkedHashMap<ContainerTarget, BlockPosition>();
        var stock = new LinkedHashMap<String, Map<BlockPosition, Integer>>();
        boolean reserve = carried.keySet().stream().anyMatch(this::needsPackingSlot);
        options.forEach((target, counts) -> counts.forEach((item, n) -> {
            int wanted = sourceAmount(item, n, carried);
            if (wanted <= 0) return;
            var entry = cargo.identity(item);
            int keep = reserve || needsPackingSlot(item) ? operationSlots(pack) : 0;
            int room = pack.cargoRemainingCapacity(item, entry.stackLimit()) - keep * entry.stackLimit();
            if (room <= 0) return;
            // A range stocktake may already have left us within reach of the source.
            var stop = stands.computeIfAbsent(target, t -> (refill || routing.range() != null)
                    && t.entrances().stream().anyMatch(p -> context.navigation().isWithinInteractionRange(
                            p, t.standingArea(), true, t.classificationStanding()))
                    ? from : stand(t));
            stock.computeIfAbsent(item, ignored -> new LinkedHashMap<>()).merge(stop, wanted, Math::addExact);
        }));
        var keys = new LinkedHashSet<>(stock.keySet());
        carried.keySet().stream().filter(item -> cargo.identity(item).kind() != EMPTY_BOX).forEach(keys::add);
        var goods = new ArrayList<TransportPlanner.Cargo>();
        for (var item : keys) {
            var entry = cargo.identity(item);
            goods.add(new TransportPlanner.Cargo(item, entry.stackLimit(), carried.getOrDefault(item, 0),
                    stock.getOrDefault(item, Map.of()), destinationOf(item), refill ? supplies.get(item) : null));
        }
        var action = schedule(from, pack, goods);
        if (action == null || action.kind() != TransportPlanner.Kind.LOAD) return null;
        var target = stands.keySet().stream().filter(t -> stands.get(t).equals(action.stand())
                && options.get(t).getOrDefault(action.id(), 0) > 0).findFirst().orElseThrow();
        return new Pickup(action, target);
    }

    private void takePlanned(Pickup pickup, Map<String, Integer> stock,
            Map<String, Integer> carried, BackpackModule.Contents pack) {
        var action = pickup.action();
        // One opening can also take other compatible stacks. Recheck actual main-inventory
        // slack and reserve the recovery slot before adding anything to this request.
        var planned = trips.pickupBatch();
        int slots = pack.cargoFreeSlots();
        boolean reserve = carried.keySet().stream().anyMatch(this::needsPackingSlot);
        var request = new LinkedHashMap<String, Integer>();
        for (var item : planned.keySet()) {
            if (!stock.containsKey(item)) continue;
            var entry = cargo.identity(item);
            int size = entry.stackLimit();
            int slack = stackSlack(pack, entry);
            boolean keep = reserve || needsPackingSlot(item);
            int spare = slots - (keep ? operationSlots(pack) : 0);
            if (spare < 0) continue;
            int amount = Math.min(stock.get(item), slack + spare * size);
            amount = Math.min(amount, planned.get(item));
            if (amount <= 0) continue;
            request.put(item, amount);
            slots -= Math.ceilDiv(Math.max(0, amount - slack), size);
            reserve = keep;
        }
        fetch(pickup.target(), request, WithdrawalPlacement.CARGO, false, action);
    }

    private boolean loadByMaterial(Map<String, Integer> carried, BackpackModule.Contents pack) {
        var donors = new LinkedHashMap<String, Integer>();
        var pooled = pooledMaterials(carried, donors);
        String focus = packingFocus(pooled, carried, pack);
        if (focus != null) {
            int full = StoragePackingPlanner.BOX_SLOTS * cargo.identity(focus).stackLimit();
            if (surveyQuota(itemRoute(cargo.identity(focus)).targets())) return true;
            int missing = full - carried.getOrDefault(focus, 0);
            if (missing <= 0) return prepack(focus, full);
            if (missing < full && freePackingShell(focus, carried, pack)) return true;
            return gather(focus, missing, carried, pack);
        }
        // With only one usable slot, keep the normal loose-first order until a stack can be topped up.
        String loose = donors.keySet().stream().filter(k -> carried.containsKey(k)
                        || donors.get(k) > 1 && pack.cargoFreeSlots() - operationSlots(pack) >= 2)
                .max(Comparator.comparing((String k) -> carried.containsKey(k))
                        .thenComparingLong(pooled::get).thenComparing(Comparator.naturalOrder())).orElse(null);
        if (loose != null && gather(loose, Integer.MAX_VALUE, carried, pack)) return true;
        // Only park remainders if delivery frees room to combine more boxes on the next trip.
        if (pack.cargoFreeSlots() == 0 && !cargo.sources.isEmpty() && donors.values().stream().anyMatch(n -> n > 1)
                && carried.keySet().stream().filter(k -> readyThisPass(k) && cargo.identity(k).kind() == LOOSE)
                        .mapToInt(k -> Math.ceilDiv(carried.get(k), cargo.identity(k).stackLimit())).sum() >= 2) {
            var remaining = new LinkedHashMap<>(carried);
            remaining.keySet().removeIf(k -> !donor(k) || unpackLimit(cargo.identity(k)) == 0);
            if (!remaining.isEmpty()) {
                stageForLater(remaining, "暂存待拆余盒", moved -> phase = Phase.DELIVERING);
                return true;
            }
        }
        return false;
    }

    private Map<ContainerTarget, String> sourceShells() {
        if (routing.range() != null) return Map.of();
        var candidates = new LinkedHashMap<ContainerTarget, String>();
        cargo.sources.forEach((source, items) -> {
            if (failedBoxSources.contains(source)) return;
            items.forEach((item, n) -> {
                if (n > 0 && cargo.identity(item).kind() == EMPTY_BOX) candidates.putIfAbsent(source, item);
            });
        });
        return candidates;
    }

    private void expectBox(ContainerTarget target, StoragePolicy policy) {
        if (failedPlacementTargets.contains(target.physicalPosition())) return;
        var entry = cargo.identity(key);
        if (entry.kind() == LOOSE && deposits.estimate(target, policy, loadFor(entry, true),
                backpack().getOrDefault(key, 0)).filter(e -> e.intoExisting() > 0).isPresent()) {
            // The exact receiver is still checked on arrival, including historical hints.
            supplies.put(key, stand(target));
            return;
        }
        if (policy.partialBoxDestinationRef() != null) {
            var external = partials(policy);
            if (!external.isEmpty()) supplies.put(key, stand(external.getFirst()));
            return;
        }
        var snapshot = deposits.usable(target);
        if (snapshot != null && new Bin(snapshot, policy).hasReceiver(loadFor(entry, true))) {
            supplies.put(key, stand(target));
            return;
        }
        requestShell(target);
    }

    private List<ContainerTarget> shellBins() {
        if (routing.range() != null) {
            if (allowedShells == null) {
                var range = routing.range();
                allowedShells = warehouse.resolveRange(range.emptyBoxSources()).stream()
                        .map(CacheLocations.Location::target).filter(range::allowsEmptyBoxSource).toList();
            }
            return allowedShells.stream().filter(t -> !checkedSupplies.contains(t)).toList();
        }
        var empty = context.workspace().cleanupPolicy().emptyBoxWarehouse();
        if (empty == null || !empty.enabled()) return List.of();
        return facility(ResourceReference.parse(empty.warehouseRef())).stream()
                .filter(t -> !checkedSupplies.contains(t)).toList();
    }

    private boolean requestShell(ContainerTarget target) {
        needsShell.add(key);
        var sources = List.copyOf(sourceShells().keySet());
        var options = sources.isEmpty() ? shellBins() : sources;
        var source = TransportPlanner.supplyStop(here(), options, WarehouseTrips::stand,
                null, List.of(stand(target)), 1);
        if (source == null) {
            supplies.remove(key);
            needsShell.remove(key);
            return false;
        }
        supplies.put(key, stand(source));
        return true;
    }

    // Pool confirmed and forecast needs in a single visit. Speculative loans must
    // fit after the known demand and leave a recovery slot.
    private boolean collectPackingShells(Map<String, Integer> carried, BackpackModule.Contents pack,
            TransportPlanner.Action next, List<TransportPlanner.Cargo> goods) {
        if (pack.freeSlots() == 0) return false;
        boolean direct = next.kind() == TransportPlanner.Kind.DELIVER;
        int held = carried.entrySet().stream().filter(e -> cargo.identity(e.getKey()).kind() == EMPTY_BOX)
                .mapToInt(Map.Entry::getValue).sum();
        int missing = Math.max(0, (int) needsShell.stream().filter(carried::containsKey).count() - held);
        var forecast = direct && !returning && held == 0
                ? forecastShells(goods, pack.freeSlots() - missing - 1) : Map.<String, Integer>of();
        if (missing == 0 && forecast.isEmpty()) return false;
        if (direct && !returning && !forecast.containsKey(next.id()) && cargo.identity(next.id()).kind() == LOOSE
                && itemRoute(cargo.identity(next.id())).targets().stream()
                        .anyMatch(t -> t.storagePolicy().mode() == StorageMode.BOX_ONLY)) return false;
        if (!direct && !needsShell.contains(next.id())) return false;
        int reserve = direct && (!forecast.isEmpty() || needsPackingSlot(next.id())) ? 1 : 0;
        int wanted = missing + forecast.values().stream().mapToInt(Integer::intValue).sum();
        int count = Math.min(wanted, pack.freeSlots() - reserve);
        if (count <= 0) return false;
        var from = here();
        var shells = sourceShells();
        var stops = goods.stream().map(TransportPlanner.Cargo::destination).toList();
        var sources = shells.keySet().stream().filter(t -> direct || stand(t).equals(next.stand())).toList();
        var source = TransportPlanner.supplyStop(from, sources, WarehouseTrips::stand,
                direct ? next.stand() : null, stops, count);
        if (source != null) {
            forecastAttempts.addAll(forecast.keySet());
            var shell = shells.get(source);
            fetch(source, Map.of(shell, Math.min(count, cargo.sources.get(source).get(shell))),
                    WithdrawalPlacement.HOTBAR_FIRST, true);
            return true;
        }
        var bins = shellBins().stream().filter(t -> direct || stand(t).equals(next.stand())).toList();
        source = TransportPlanner.supplyStop(from, bins, WarehouseTrips::stand,
                direct ? next.stand() : null, stops, count);
        if (source == null) return false;
        forecastAttempts.addAll(forecast.keySet());
        collectWarehouseShells(source, count, reserve);
        return true;
    }

    private void collectWarehouseShells(ContainerTarget source, int requested, int reserve) {
        checkedSupplies.add(source);
        var scan = warehouse.stocktakeBestEffort(List.of(source));
        run(scan, false, result -> {
            if (yieldRequested || stopping && !returning) return;
            if (scan.successfulCount() == 0) {
                anomaly(source, "空盒仓库", result.message());
                return;
            }
            refresh(false);
            int slots = context.inventory().backpackContents().orElseThrow().freeSlots() - reserve;
            var snapshot = warehouses.lastSlotRead(context, source);
            if (slots <= 0) {
                waitingForSpace.addAll(needsShell);
                checkedSupplies.remove(source);
                return;
            }
            if (snapshot.isEmpty()) return;
            var request = new LinkedHashMap<String, Integer>();
            int left = Math.min(slots, requested);
            for (var stack : ClassificationManifest.from(snapshot.get()).stacks()) {
                if (stack.kind() != EMPTY_BOX) continue;
                int count = Math.min(left, stack.count());
                request.merge(stack.key(), count, Math::addExact);
                left -= count;
                if (left == 0) break;
            }
            if (request.isEmpty()) return;
            var take = moves.withdrawal(source, request, WithdrawalPlacement.HOTBAR_FIRST);
            run(moves.visit(take), false, receipt -> {
                rememberShells(source, take.transferred());
                if (!take.transferred().isEmpty()) checkedSupplies.remove(source);
                if (receipt.state() == TaskModuleState.FAILED) anomaly(source, "顺路取空盒", receipt.message());
            });
        });
    }

    private void rememberShells(ContainerTarget source, Map<String, Integer> received) {
        received.forEach((item, count) -> collectedShells.computeIfAbsent(item, ignored -> new ArrayDeque<>())
                .addAll(Collections.nCopies(count, source)));
        // Only confirmed shells remove a pending supply stop. An empty slot is no
        // longer needed to borrow a box that is already in the player's inventory.
        int held = collectedShells.values().stream().mapToInt(Deque::size).sum();
        needsShell.stream().limit(held).forEach(supplies::remove);
    }

    // Loose and intact cargo take precedence. Leave room to recover the opened box and borrow another.
    private boolean fitsAlongsideCargo(ClassificationManifest.Entry box, BackpackModule.Contents pack) {
        int slots = pack.cargoFreeSlots() - Math.max(0, 2 - pack.hotbarFreeSlots());
        if (pack.cargoFreeSlots() == 0 || slots < 0) return false;
        for (var part : box.contents().entrySet()) {
            if (!hasTarget(box, part.getKey())) continue;
            var material = cargo.identity(part.getKey());
            int extra = Math.max(0, part.getValue() - stackSlack(pack, material));
            slots -= Math.ceilDiv(extra, material.stackLimit());
            if (slots < 0) return false;
        }
        return true;
    }

    private static int stackSlack(BackpackModule.Contents pack, ClassificationManifest.Entry entry) {
        return pack.cargoRemainingCapacity(entry.key(), entry.stackLimit()) - pack.cargoFreeSlots() * entry.stackLimit();
    }

    private static int operationSlots(BackpackModule.Contents pack) {
        return pack.hotbarFreeSlots() == 0 ? 1 : 0;
    }

    private boolean needsPackingSlot(String item) {
        var entry = cargo.identity(item);
        if (entry.kind() != LOOSE) return false;
        if (routing.range() != null) return plan.destinations().stream()
                .anyMatch(bin -> rangeMode(bin) != RegionStorageMode.NORMAL);
        var path = itemRoute(entry);
        if (path.targets().isEmpty()) {
            var target = routing.unmatched();
            return target != null && usesBoxes(target);
        }
        if (!overflowProgress.containsKey(item)) {
            for (var zone = path; zone != null; zone = zone.next()) {
                if (zone.targets().stream().anyMatch(t -> t.storagePolicy().mode() != StorageMode.NORMAL)) return true;
            }
        }
        return routing.fallbacks(path).stream().skip(overflowProgress.getOrDefault(item, 0))
                .anyMatch(this::usesBoxes);
    }

    private boolean usesBoxes(WarehouseDeliveryPolicy.Target target) {
        return range(target.ref()).stream().anyMatch(bin -> target.modeFor(bin) != RegionStorageMode.NORMAL);
    }

    private void stageEmptyShells(Map<String, Integer> shells) {
        stageForLater(shells, "暂存空盒", moved -> {
            if (!moved) stopWithCargo(labels.source() + "无法暂存空盒，背包空间不足");
        });
    }

    // Unlike rejected goods, these items are still available to the next source batch.
    private void stageForLater(Map<String, Integer> items, String action, Consumer<Boolean> done) {
        var range = moves.deposit(List.copyOf(cargo.sources.keySet()), items, (request, result) -> {
            status = action + " " + request.target().position();
            request.transferred().forEach((k, n) -> cargo.sources.get(request.target()).merge(k, n, Math::addExact));
            if (result.state() == TaskModuleState.FAILED) anomaly(request.target(), action, result.message());
        });
        run(range, true, result -> {
            if (!stopping) done.accept(!range.confirmed().isEmpty());
        });
    }

    private void fetch(ContainerTarget target, Map<String, Integer> items, WithdrawalPlacement placement) {
        fetch(target, items, placement, false);
    }

    private void fetch(ContainerTarget target, Map<String, Integer> items, WithdrawalPlacement placement, boolean shells) {
        fetch(target, items, placement, shells, null);
    }

    private void fetch(ContainerTarget target, Map<String, Integer> items, WithdrawalPlacement placement,
            boolean shells, TransportPlanner.Action action) {
        status = "取出 " + items + "，位置 " + target.position();
        var request = moves.withdrawal(target, items, placement);
        run(moves.visit(request), phase == Phase.LOADING, result -> {
            var received = request.transferred();
            if (action != null) trips.confirm(received.getOrDefault(action.id(), 0));
            if (!received.isEmpty()) {
                lastSource = target;
                if (!carryOver.isEmpty() && placement == WithdrawalPlacement.CARGO) refilled = true;
                if (shells) rememberShells(target, received);
            }
            var snapshot = request.hasFinalObservation() ? CacheSnapshot.from(request.contents()) : null;
            if (deferredReads.remove(target)) {
                if (snapshot == null) {
                    context.workspace().warehouse().recheck(target);
                    unverifiedSources.add(target.position());
                    cargo.sources.remove(target);
                    anomaly(target, "来源取货", "未核对来源箱，" + result.message());
                    return;
                }
                // The first withdrawal is also the inspection. Its final menu already
                // excludes received items and may contain newly arrived goods.
                var pending = cargo.readSource(ClassificationManifest.from(snapshot));
                for (var excluded : leftInPlace.getOrDefault(target.physicalPosition(), Map.of()).entrySet()) {
                    pending.computeIfPresent(excluded.getKey(), (key, n) -> Math.max(0, n - excluded.getValue()));
                }
                cargo.sources.put(target, pending);
                for (var item : items.keySet()) {
                    if (!stopping && received.getOrDefault(item, 0) == 0 && pending.getOrDefault(item, 0) > 0) {
                        anomaly(target, "来源取货", reconcileSource(target, item, 0, snapshot));
                    }
                }
                return;
            }
            var pending = cargo.sources.get(target);
            items.forEach((item, amount) -> {
                int moved = received.getOrDefault(item, 0);
                pending.put(item, pending.get(item) - moved);
                if (moved < amount && (!stopping || phase == Phase.DELIVERING)) {
                    String remainder = reconcileSource(target, item, moved, snapshot);
                    anomaly(target, "来源取货", item + " 实收 " + moved + "/" + amount + "，" + result.message() + "，" + remainder);
                }
            });
        });
    }

    private String reconcileSource(ContainerTarget target, String item, int moved, CacheSnapshot snapshot) {
        if (snapshot == null) {
            unverifiedSources.add(target.position());
            cargo.sources.remove(target);
            return "未核对来源箱";
        }
        int excluded = leftInPlace.getOrDefault(target.physicalPosition(), Map.of()).getOrDefault(item, 0);
        int left = Math.max(0, snapshot.counts().getOrDefault(item, 0) - excluded);
        var pending = cargo.sources.get(target);
        if (moved == 0 && left > 0) {
            sourceRemainders.computeIfAbsent(target.position(), p -> new LinkedHashMap<>()).merge(item, left, Math::addExact);
            leaveInPlace(target, item, left);
            pending.remove(item);
            return "未处理来源物品 " + item + "=" + left;
        }
        pending.put(item, left);
        return "箱内待取 " + left + " 件";
    }

    private boolean donor(String item) {
        var kind = cargo.identity(item).kind();
        return kind == PARTIAL_BOX || kind == MIXED_BOX;
    }

    private WarehouseCatalog.Route itemRoute(ClassificationManifest.Entry entry) {
        var pending = continuing.get(entry.key());
        if (pending != null) return pending;
        // A mixed box is ready for delivery only after all claimed contents have been removed.
        if (entry.kind() == MIXED_BOX) return plan.catalog().mixedBoxRoute();
        if (entry.contents().size() == 1) {
            String material = entry.contents().keySet().iterator().next();
            return cargo.route(material, entry.contentLimits().get(material));
        }
        return cargo.route(entry.key(), entry.stackLimit());
    }

    private int unpackLimit(ClassificationManifest.Entry entry) {
        if (packedCredit.containsKey(entry.key()) || overflowProgress.containsKey(entry.key())) return 0;
        if (entry.kind() == MIXED_BOX) {
            if (!plan.catalog().mixedBoxRoute().targets().isEmpty() && !plan.preprocessSourceBoxes()) return 0;
            return entry.contents().keySet().stream().anyMatch(item -> hasTarget(entry, item))
                    ? Integer.MAX_VALUE : 0;
        }
        if (entry.kind() != FULL_BOX && entry.kind() != PARTIAL_BOX) return 0;
        var targets = itemRoute(entry).targets();
        if (targets.isEmpty()) return 0;
        var mode = targets.getFirst().storagePolicy().mode();
        // Keep a pure half intact until the receiving bin is known, unless we need it for a source batch.
        if (mode == StorageMode.NORMAL || entry.kind() == PARTIAL_BOX && plan.preprocessSourceBoxes()
                && phase == Phase.LOADING && mode == StorageMode.PER_ITEM_MIXED) {
            return Integer.MAX_VALUE;
        }
        if (entry.kind() == FULL_BOX && mode == StorageMode.PER_ITEM_MIXED) {
            String material = entry.contents().keySet().iterator().next();
            return (int) Math.max(0, looseDeficit(targets, material, entry.contentLimits().get(material))
                    - pooledMaterials(backpack(), null).getOrDefault(material, 0L));
        }
        return 0;
    }

    private boolean hasTarget(ClassificationManifest.Entry box, String item) {
        return !cargo.route(item, box.contentLimits().get(item)).targets().isEmpty();
    }

    private boolean prepareCarriedBoxes(Map<String, Integer> carried, BackpackModule.Contents pack) {
        for (String item : carried.keySet()) {
            if (!readyThisPass(item)) continue;
            var entry = cargo.identity(item);
            if (entry.kind() == FULL_BOX && surveyQuota(itemRoute(entry).targets())) return true;
            int unpack = unpackLimit(entry);
            if (unpack > 0) {
                unpack(entry, unpack, pack, null);
                return true;
            }
        }
        return false;
    }

    private int unpackSlots(ClassificationManifest.Entry entry, BackpackModule.Contents pack) {
        // Placing a single box releases its slot. With no hotbar space that slot is needed for recovery.
        int free = pack.cargoFreeSlots();
        int reserve = operationSlots(pack);
        return pack.boxes().stream().filter(b -> !b.locked() && b.key().equals(entry.key()))
                .mapToInt(b -> b.count() > 1 ? free - reserve
                        : free + (b.slot() >= 9 && reserve == 0 ? 1 : 0))
                .min().orElse(-1);
    }

    private void unpack(ClassificationManifest.Entry entry, int maximum, BackpackModule.Contents pack, String focus) {
        var request = new LinkedHashMap<String, Integer>();
        int slots = unpackSlots(entry, pack);
        for (var part : entry.contents().entrySet()) {
            if (focus != null && !part.getKey().equals(focus)) continue;
            if (!hasTarget(entry, part.getKey())) continue;
            var material = cargo.identity(part.getKey());
            int slack = stackSlack(pack, material);
            if (slots < 0) break;
            int count = Math.min(maximum, Math.min(part.getValue(), slack + slots * material.stackLimit()));
            if (count > 0) {
                request.put(part.getKey(), count);
                slots -= Math.ceilDiv(Math.max(0, count - slack), material.stackLimit());
            }
        }
        if (request.isEmpty()) {
            var ready = backpack().keySet().stream().filter(k -> !k.equals(entry.key())
                    && unpackLimit(cargo.identity(k)) == 0).toList();
            if (beginDelivery(ready)) return;
            if (!deferred.isEmpty() || !waitingForSpace.isEmpty() || !rejected.isEmpty()) endDeliveryPass(backpack());
            else returnCargo(Map.of(entry.key(), 1), "缺少拆盒和回收空间");
            return;
        }
        var site = phase == Phase.LOADING && plan.preprocessSourceBoxes() ? sourceSite()
                : itemRoute(entry).targets().stream().filter(t -> t.storagePolicy().mode() != StorageMode.NORMAL
                || request.keySet().stream().anyMatch(k -> deposits.query(t, StoragePolicy.DEFAULT,
                        loadFor(cargo.identity(k), true)) != Status.FULL))
                .findFirst().orElseGet(this::sourceSite);
        unpackAt(site, entry, request, false);
    }

    private void unpackAt(ContainerTarget site, ClassificationManifest.Entry entry,
            Map<String, Integer> request, boolean supplyingLoose) {
        workBox(site, entry.key(), request, true, work -> {
            var pending = continuing.get(entry.key());
            if (pending != null) {
                work.moved().keySet().forEach(item -> continuing.putIfAbsent(item, pending));
                String remainder = work.recovered().actualBoxItemKey();
                if (!ItemIdentity.isEmptyBox(remainder)) {
                    continuing.putIfAbsent(remainder, pending);
                    if (supplyingLoose) splitRemainders.add(remainder);
                }
            }
            if (work.moved().isEmpty() && !stopping) stopWithCargo("来源盒没有可确认取出的物品");
        });
    }

    static boolean considerSpare(AdaptiveCache.Advice advice, WarehouseDepositQuery.PackingEstimate estimate) {
        return !advice.checkBeforeRelying() && (estimate.current() || advice.frequent())
                && estimate.intoExisting() == 0 && !estimate.checkExternal() && estimate.newBoxes() > 0;
    }

    // Forecast the whole direct batch before passing a supply point. No prediction
    // changes delivery priority or the quantities recorded by the warehouse.
    private Map<String, Integer> forecastShells(List<TransportPlanner.Cargo> goods, int room) {
        if (room <= 0) return Map.of();
        var requested = new LinkedHashMap<String, Integer>();
        for (var shipment : goods) {
            String item = shipment.id();
            if (!readyThisPass(item) || needsShell.contains(item) || forecastAttempts.contains(item)
                    || overflowProgress.containsKey(item)) continue;
            var entry = cargo.identity(item);
            if (entry.kind() != LOOSE) continue;
            var targets = itemRoute(entry).targets();
            if (targets.isEmpty()) continue;
            var target = targets.getFirst();
            var policy = target.storagePolicy();
            if (policy.mode() == StorageMode.NORMAL || !stand(target).equals(shipment.destination())
                    || failedTargets.contains(target.physicalPosition())
                    || failedPlacementTargets.contains(target.physicalPosition())) continue;
            var advice = context.workspace().warehouse().advice(target, ItemIdentity.base(item), false);
            if (advice.checkBeforeRelying()) continue;
            int needed;
            if (deposits.snapshot(target) != null) {
                var allocation = planned.get(item);
                if (allocation == null || allocation.requiresInspectionOrLoan()) continue;
                needed = allocation.shells();
                if (needed == 0) continue;
            } else {
                if (!advice.frequent()) continue;
                var estimate = deposits.estimate(target, policy, loadFor(entry, true), shipment.carried());
                if (estimate.isEmpty() || !considerSpare(advice, estimate.get())) continue;
                needed = 1;
            }
            int count = Math.min(room, needed);
            requested.put(item, count);
            room -= count;
            if (room == 0) break;
        }
        return requested;
    }

    // A postponed loan does not postpone its prerequisite inspection. Only the first
    // eligible bin in the current zone may compete with other stops, never a fallback.
    private boolean checkBeforeDeparture(Map<String, Integer> carried, TransportPlanner.Action next) {
        if (returning || deferred.isEmpty() || next.kind() != TransportPlanner.Kind.DELIVER) return false;
        var checks = new ArrayList<ContainerTarget>();
        for (var item : deferred) {
            if (!carried.containsKey(item) || !supplies.containsKey(item)
                    || overflowProgress.containsKey(item) || waitingForSpace.contains(item)) continue;
            var entry = cargo.identity(item);
            for (var bin : itemRoute(entry).targets()) {
                if (failedTargets.contains(bin.physicalPosition())
                        || deposits.query(bin, bin.storagePolicy(), loadFor(entry, true)) == Status.FULL) continue;
                if (bin.storagePolicy().mode() != StorageMode.NORMAL && deposits.snapshot(bin) == null) {
                    checks.add(bin);
                }
                break;
            }
        }
        var first = trips.nextCheck(here(), deferred, checks);
        if (first == null) return false;
        inspectBin(first, snapshot -> {});
        return true;
    }

    private boolean beginDelivery(Collection<String> ready) {
        var carried = backpack();
        var pack = context.inventory().backpackContents().orElseThrow();
        var eligible = ready.stream().filter(this::readyThisPass)
                .filter(k -> cargo.identity(k).kind() != EMPTY_BOX).toList();
        if (eligible.isEmpty()) return false;
        boolean prioritize = routing.preferMatched() && eligible.stream().anyMatch(k -> !itemRoute(cargo.identity(k)).targets().isEmpty());
        var goods = new ArrayList<TransportPlanner.Cargo>();
        for (var item : eligible) {
            var entry = cargo.identity(item);
            if (prioritize && itemRoute(entry).targets().isEmpty()) continue;
            // The loose quota must reflect the units just unpacked before this
            // material's remaining box can be considered for splitting again.
            if (entry.contents().size() == 1 && eligible.contains(entry.contents().keySet().iterator().next())) continue;
            goods.add(new TransportPlanner.Cargo(item, entry.stackLimit(), carried.get(item),
                    Map.of(), destinationOf(item), returning ? supplies.get(item) : null));
        }
        // Keep confirmed partial balances visible while other direct cargo is being
        // delivered. Erasing one here would also erase its opportunity to combine.
        for (var item : partialDeliveries) {
            if (deferred.contains(item) && carried.containsKey(item)) {
                goods.add(new TransportPlanner.Cargo(item, cargo.identity(item).stackLimit(),
                        carried.get(item), Map.of(), destinationOf(item), null));
            }
        }
        var action = schedule(here(), pack, goods);
        if (action != null && deferred.contains(action.id())) {
            goods.removeIf(c -> deferred.contains(c.id()));
            action = schedule(here(), pack, goods);
        }
        if (action == null) {
            if (pack.freeSlots() == 0) {
                for (var item : goods) if (item.supply() != null) waitingForSpace.add(item.id());
            }
            return false;
        }
        var entry = cargo.identity(action.id());
        var candidate = itemRoute(entry);
        if (entry.kind() == FULL_BOX && surveyQuota(candidate.targets())) return true;
        if ((!stopping && !yieldRequested || returning && action.kind() == TransportPlanner.Kind.SUPPLY)
                && (collectPackingShells(carried, pack, action, goods)
                || checkBeforeDeparture(carried, action))) return true;
        key = action.id();
        approvedSupply = action.kind() == TransportPlanner.Kind.SUPPLY ? action.stand() : null;
        needsShell.remove(key);
        supplies.remove(key);
        route = candidate;
        delivery = action.kind() == TransportPlanner.Kind.DELIVER ? action : null;
        confirmedDelivery = 0;
        startRoute();
        return true;
    }

    private Map<String, Long> pooledMaterials(Map<String, Integer> carried, Map<String, Integer> donors) {
        var totals = new LinkedHashMap<String, Long>();
        var stores = new ArrayList<Map<String, Integer>>();
        stores.add(carried);
        stores.addAll(cargo.sources.values());
        for (var store : stores) {
            store.forEach((key, count) -> {
                if (count <= 0) return;
                var entry = cargo.identity(key);
                if (entry.kind() == LOOSE) totals.merge(key, (long) count, Long::sum);
                else if (donor(key)) {
                    boolean open = donors != null && unpackLimit(entry) > 0;
                    entry.contents().forEach((k, n) -> {
                        totals.merge(k, (long) count * n, Long::sum);
                        if (open && hasTarget(entry, k)) donors.merge(k, count, Integer::sum);
                    });
                }
            });
        }
        return totals;
    }

    // A mixed donor may have left a small remainder. Empty it before the last stacks fill the pack.
    private boolean freePackingShell(String focus, Map<String, Integer> carried, BackpackModule.Contents pack) {
        if (cargo.sources.isEmpty() || hasSourceShell()
                || carried.keySet().stream().anyMatch(k -> cargo.identity(k).kind() == EMPTY_BOX)) return false;
        for (String item : carried.keySet()) {
            var box = cargo.identity(item);
            if (box.kind() != PARTIAL_BOX || box.contents().containsKey(focus)
                    || !readyThisPass(item) || unpackLimit(box) == 0) continue;
            String other = box.contents().keySet().iterator().next();
            var material = cargo.identity(other);
            int slots = unpackSlots(box, pack);
            if (slots < 0 || slots * material.stackLimit() + stackSlack(pack, material)
                    < box.contents().get(other)) continue;
            workBox(sourceSite(), item, box.contents(), true, work -> {
                if (stopping) return;
                if (work.moved().isEmpty()) stopWithCargo("来源盒没有可确认取出的物品");
                else stageForLater(work.moved(), "暂存拆盒余料", moved -> {});
            });
            return true;
        }
        return false;
    }

    private boolean gather(String material, int missing, Map<String, Integer> carried, BackpackModule.Contents pack) {
        var entry = cargo.identity(material);
        int slack = stackSlack(pack, entry);
        for (String item : carried.keySet()) {
            var box = cargo.identity(item);
            if (!donor(item) || !box.contents().containsKey(material) || !readyThisPass(item)) continue;
            int slots = unpackSlots(box, pack);
            if (slots < 0 || slots == 0 && slack == 0) continue;
            unpack(box, missing, pack, material);
            return true;
        }
        int slots = pack.cargoFreeSlots() - operationSlots(pack);
        if (slots <= 0) {
            if (cargo.sources.isEmpty() || pack.boxes().stream().noneMatch(b -> !b.locked() && b.slot() >= 9
                    && carried.containsKey(b.key()) && cargo.identity(b.key()).kind() == EMPTY_BOX)) return false;
            var shells = new LinkedHashMap<>(carried);
            shells.keySet().removeIf(k -> cargo.identity(k).kind() != EMPTY_BOX);
            stageEmptyShells(shells);
            return true;
        }
        var requests = new LinkedHashMap<ContainerTarget, Map<String, Integer>>();
        for (var source : cargo.sources.entrySet()) {
            int loose = source.getValue().getOrDefault(material, 0);
            if (loose > 0) {
                int count = Math.min(missing, Math.min(loose, slack + slots * entry.stackLimit()));
                requests.put(source.getKey(), Map.of(material, count));
                continue;
            }
            for (var item : source.getValue().entrySet()) {
                if (item.getValue() <= 0 || !donor(item.getKey())) continue;
                var box = cargo.identity(item.getKey());
                if (!box.contents().containsKey(material)) continue;
                requests.put(source.getKey(), Map.of(item.getKey(), 1));
                break;
            }
        }
        if (requests.isEmpty()) return false;
        // These are mutually alternative inputs to the same prepacking operation.
        // Their receipts also keep this trip in its loading phase after packing.
        var goods = new ArrayList<TransportPlanner.Cargo>();
        var stock = new LinkedHashMap<String, Map<BlockPosition, Integer>>();
        requests.forEach((target, items) -> items.forEach((item, n) ->
                stock.computeIfAbsent(item, ignored -> new LinkedHashMap<>()).merge(stand(target), n, Math::addExact)));
        var destination = destinationOf(material);
        stock.forEach((item, counts) -> goods.add(new TransportPlanner.Cargo(item,
                cargo.identity(item).stackLimit(), 0, counts, destination, null)));
        var action = trips.next(here(), pack, goods);
        if (action == null) return false;
        var source = requests.keySet().stream().filter(t -> stand(t).equals(action.stand())
                && requests.get(t).containsKey(action.id())).findFirst().orElseThrow();
        int amount = Math.min(requests.get(source).get(action.id()), action.count());
        fetch(source, Map.of(action.id(), amount), WithdrawalPlacement.CARGO, false, action);
        return true;
    }

    private String packingFocus(Map<String, Long> totals, Map<String, Integer> carried, BackpackModule.Contents pack) {
        int shells = (int) pack.boxes().stream().filter(b -> !b.locked() && b.slot() >= 9
                && carried.getOrDefault(b.key(), 0) >= b.count() && cargo.identity(b.key()).kind() == EMPTY_BOX).count();
        for (var total : totals.entrySet()) {
            String item = total.getKey();
            var entry = cargo.identity(item);
            int size = entry.stackLimit();
            int full = StoragePackingPlanner.BOX_SLOTS * size;
            var targets = itemRoute(entry).targets();
            if (total.getValue() < full || targets.isEmpty() || targets.getFirst().storagePolicy().mode() == StorageMode.NORMAL
                    || targets.getFirst().storagePolicy().ordered()) continue;
            int deficit = targets.getFirst().storagePolicy().mode() == StorageMode.PER_ITEM_MIXED
                    ? looseDeficit(targets, item, size) : 0;
            // Placing the donor releases its cargo slot when the shell can return to the hotbar.
            boolean freesSlot = pack.hotbarFreeSlots() > 0 && pack.boxes().stream().anyMatch(b ->
                    !b.locked() && b.slot() >= 9 && b.count() == 1 && carried.containsKey(b.key())
                            && donor(b.key()) && cargo.identity(b.key()).contents().containsKey(item));
            int capacity = carried.getOrDefault(item, 0) + stackSlack(pack, entry)
                    + Math.max(0, pack.cargoFreeSlots() + shells + (freesSlot ? 1 : 0) - operationSlots(pack)) * size;
            if (total.getValue() - full >= deficit && capacity >= full) return item;
        }
        return null;
    }

    private ContainerTarget sourceSite() {
        return lastSource == null ? anchor() : lastSource;
    }

    private boolean prepack(String item, int amount) {
        var target = sourceSite();
        if (failedPlacementTargets.contains(target.physicalPosition())) return false;
        String shell = backpack().keySet().stream().filter(k -> cargo.identity(k).kind() == EMPTY_BOX)
                .findFirst().orElse(null);
        if (shell != null) {
            workBox(target, shell, Map.of(item, amount), false, work -> {
                if (!stopping && work.moved().getOrDefault(item, 0) != amount) {
                    stopWithCargo("来源装盒未达到计划数量，已收回潜影盒");
                }
            });
            return true;
        }
        if (context.inventory().backpackContents().orElseThrow().freeSlots() == 0) return false;
        var shells = sourceShells();
        var source = WarehouseTrips.first(here(), shells.keySet());
        if (source == null) return false;
        fetch(source, Map.of(shells.get(source), 1), WithdrawalPlacement.HOTBAR_FIRST);
        return true;
    }

    private boolean surveyQuota(List<ContainerTarget> targets) {
        var pending = targets.stream().filter(t -> t.storagePolicy().mode() == StorageMode.PER_ITEM_MIXED)
                .filter(t -> !failedTargets.contains(t.physicalPosition()) && deposits.usable(t) == null).toList();
        if (pending.isEmpty()) return false;
        var scan = warehouse.stocktakeBestEffort(pending);
        run(scan, phase == Phase.LOADING, result -> {
            for (var failure : scan.failures()) {
                failedTargets.add(failure.target().physicalPosition());
                anomaly(failure.target(), "散货配额盘点", failure.reason());
            }
        });
        return true;
    }

    private int looseDeficit(List<ContainerTarget> targets, String item, int limit) {
        return allocations.deficit(targets.stream().filter(t -> !failedTargets.contains(t.physicalPosition()))
                .toList(), item, limit);
    }

    private void startRoute() {
        if (routing.range() != null) enterRange(Stage.RANGE, plan.destinations(), this::rangeMode, 0);
        else if (overflowProgress.containsKey(key)) enterOverflow(overflowProgress.get(key));
        else if (route.targets().isEmpty()) enterRemainder(Stage.UNMATCHED, routing.unmatched());
        else enter(Stage.PRIMARY, route.targets());
    }

    private void enterOverflow(int index) {
        overflowIndex = index;
        overflowProgress.put(key, index);
        enterRemainder(Stage.OVERFLOW, routing.fallbacks(route).get(index));
    }

    private void enterRemainder(Stage next, WarehouseDeliveryPolicy.Target target) {
        if (target == null) enter(next, List.of());
        else enterRange(next, range(target.ref()), target::modeFor, 0);
    }

    // Keep ordered destinations separate at each policy boundary, including within a warehouse.
    private void enterRange(Stage next, List<CacheLocations.Location> bins,
            Function<CacheLocations.Location, RegionStorageMode> modeFor, int start) {
        var mode = bins.isEmpty() ? RegionStorageMode.NORMAL : modeFor.apply(bins.get(start));
        int end = start;
        while (end < bins.size() && modeFor.apply(bins.get(end)) == mode) end++;
        boolean incompatible = mode == RegionStorageMode.BOX_PURE && cargo.identity(key).kind() == MIXED_BOX;
        enter(next, incompatible ? List.of() : bins.subList(start, end).stream().map(CacheLocations.Location::target).toList());
        regionMode = mode;
        segmentMode = modeFor;
        orderedBins = bins;
        segmentStart = start;
        segmentEnd = end;
        shellsFirst = !requireEmptyContainers() && mode != RegionStorageMode.NORMAL
                && destinations.size() > 1 && cargo.identity(key).kind() == LOOSE;
        partialsFirst = shellsFirst && routing.refillExisting();
    }

    private void enter(Stage next, List<ContainerTarget> targets) {
        phase = Phase.DELIVERING;
        stage = next;
        regionMode = RegionStorageMode.NORMAL;
        orderedBins = List.of();
        segmentStart = segmentEnd = 0;
        partialsFirst = false;
        shellsFirst = false;
        packingFailure = null;
        destinations = targets;
        destination = 0;
        reachable = false;
        accessFailed = false;
        unverifiedSpace = false;
    }

    private void deliver() {
        refresh(false);
        int count = backpack().getOrDefault(key, 0);
        if (count == 0) { stage = null; return; }
        if (destination == destinations.size()) { advanceStage(count); return; }
        if (stage == Stage.PRIMARY && destination == 0) {
            if (destinations.stream().noneMatch(this::needsInspection)
                    && deposits.query(destinations, loadFor(cargo.identity(key), true)) == Status.FULL) {
                reachable = true;
                advanceStage(count);
                return;
            }
            if (surveyQuota(destinations)) return;
        }
        ContainerTarget target = destinations.get(destination++);
        if (failedTargets.contains(target.physicalPosition())) { accessFailed = true; return; }
        if (!needsInspection(target) && availability(target) == Status.FULL) { reachable = true; return; }
        if (packsAt(target)) {
            if (context.workspace().warehouse().advice(target).checkBeforeRelying()) {
                supplies.remove(key);
                needsShell.remove(key);
                readBin(target, count);
                return;
            }
            if (stage == Stage.PRIMARY && cargo.identity(key).kind() == LOOSE
                    && packingPolicy(target).mode() == StorageMode.BOX_ONLY
                    && !failedPlacementTargets.contains(target.physicalPosition())
                    && backpack().keySet().stream().noneMatch(k -> cargo.identity(k).kind() == EMPTY_BOX)
                    && deferDelivery()) {
                expectBox(target, target.storagePolicy());
                return;
            }
            // Only an external half-box point may still be unknown after reading the main chest.
            var snapshot = deposits.snapshot(target);
            if (snapshot == null) {
                readBin(target, count);
            }
            else planBin(target, snapshot, count);
            return;
        }
        // The warehouse settles one ordinary stop. On a short receipt, put the rest
        // of the ordered range back in competition with other shipments.
        if (stage == Stage.PRIMARY && destination < destinations.size() && cargo.identity(key).kind() != EMPTY_BOX) {
            var request = new LinkedHashMap<String, Integer>();
            request.put(key, count);
            if (destination == 1 && destinations.stream().allMatch(t -> t.storagePolicy().mode() == StorageMode.NORMAL)) {
                backpack().forEach((item, n) -> {
                    if (!item.equals(key) && readyThisPass(item) && sharesRange(item)) request.put(item, n);
                });
            }
            var visit = depositRange(List.of(target), request, true);
            run(visit, false, result -> {
                if (visit.confirmed().getOrDefault(key, 0) < count) {
                    continuing.put(key, new WarehouseCatalog.Route(route.zoneIndex(),
                            destinations.subList(destination, destinations.size()), route.localOverflow(), route.next()));
                }
                stage = null;
            });
            return;
        }
        // A range receives only consecutive ordinary bins. A later policy cannot take their place.
        var ordinary = new ArrayList<ContainerTarget>();
        ordinary.add(target);
        while (destination < destinations.size()) {
            var candidate = destinations.get(destination);
            if (stage == Stage.PRIMARY && candidate.storagePolicy().mode() != StorageMode.NORMAL) break;
            destination++;
            if (failedTargets.contains(candidate.physicalPosition())) accessFailed = true;
            else if (availability(candidate) == Status.FULL) reachable = true;
            else ordinary.add(candidate);
        }
        var batch = new LinkedHashMap<String, Integer>();
        batch.put(key, count);
        if (ordinary.size() == destinations.size()) {
            backpack().forEach((item, n) -> {
                if (!item.equals(key) && readyThisPass(item) && sharesRange(item)) batch.put(item, n);
            });
        }
        if (depositShells() && segmentStart == 0 && regionMode == RegionStorageMode.NORMAL
                && segmentEnd == orderedBins.size()) batch.putAll(cargoShells(backpack()));
        run(depositRange(ordinary, batch, true), false, ignored -> {});
    }

    // Another item may still fit an earlier segment, e.g. its own pure half-box.
    private boolean reachedSegment(ClassificationManifest.Entry entry) {
        return segmentStart == 0 || firstAvailable(orderedBins.subList(0, segmentStart), segmentMode, entry, stage) == null;
    }

    // A common first chest alone is insufficient. Every bin, its order, stand
    // and policy must match before a single warehouse request can own both loads.
    private boolean sharesRange(String item) {
        var entry = cargo.identity(item);
        if (entry.kind() == EMPTY_BOX || unpackLimit(entry) > 0 || !reachedSegment(entry)) return false;
        if (stage == Stage.RANGE) return regionMode == RegionStorageMode.NORMAL
                || entry.kind() != LOOSE && (regionMode != RegionStorageMode.BOX_PURE || entry.kind() != MIXED_BOX);
        if (stage == Stage.OVERFLOW) {
            if (regionMode != RegionStorageMode.NORMAL || !Objects.equals(overflowProgress.get(item), overflowIndex)) return false;
            var fallback = routing.fallbacks(itemRoute(entry));
            return overflowIndex < fallback.size()
                    && fallback.get(overflowIndex).equals(routing.fallbacks(route).get(overflowIndex));
        }
        if (overflowProgress.containsKey(item)) return false;
        var path = itemRoute(entry);
        if (stage == Stage.PRIMARY) {
            return entry.kind() == LOOSE && path.targets().equals(destinations)
                    && availabilityForFirstBin(entry);
        }
        if (stage != Stage.UNMATCHED || !path.targets().isEmpty()) return false;
        if (regionMode != RegionStorageMode.NORMAL && entry.kind() == LOOSE) return false;
        return regionMode != RegionStorageMode.BOX_PURE || entry.kind() != MIXED_BOX;
    }

    private boolean availabilityForFirstBin(ClassificationManifest.Entry entry) {
        var first = destinations.getFirst();
        return deposits.query(first, first.storagePolicy(), loadFor(entry, true)) != Status.FULL;
    }

    private int sourceAmount(String item, int count, Map<String, Integer> carried) {
        if (!depositShells() && ItemIdentity.isEmptyBox(item)) return 0;
        if (!selectedCargo()) return count;
        return Math.min(count, Math.max(0, rangeRemaining.getOrDefault(item, 0) - carried.getOrDefault(item, 0)));
    }

    private boolean hasPendingCargo() {
        var carried = selectedCargo() ? backpack() : Map.<String, Integer>of();
        return cargo.sources.values().stream().anyMatch(source -> source.entrySet().stream()
                .anyMatch(item -> sourceAmount(item.getKey(), item.getValue(), carried) > 0));
    }

    private boolean hasSourceShell() {
        return cargo.sources.entrySet().stream().filter(s -> !failedBoxSources.contains(s.getKey()))
                .anyMatch(s -> s.getValue().entrySet().stream()
                        .anyMatch(item -> item.getValue() > 0 && cargo.identity(item.getKey()).kind() == EMPTY_BOX));
    }

    private boolean packsAt(ContainerTarget target) {
        if (stage == Stage.PRIMARY) return target.storagePolicy().mode() != StorageMode.NORMAL;
        return regionMode != RegionStorageMode.NORMAL
                && (stage == Stage.OVERFLOW || cargo.identity(key).kind() == LOOSE);
    }

    private StoragePolicy packingPolicy(ContainerTarget target) {
        return stage == Stage.PRIMARY ? target.storagePolicy() : BOX_ONLY;
    }

    private Status availability(ContainerTarget target) {
        var entry = cargo.identity(key);
        if (stage == Stage.PRIMARY) return deposits.query(target, target.storagePolicy(), loadFor(entry, true));
        return remainderAvailability(target, entry, stage, regionMode);
    }

    private Status remainderAvailability(ContainerTarget bin, ClassificationManifest.Entry entry, Stage next,
            RegionStorageMode mode) {
        boolean pack = mode != RegionStorageMode.NORMAL;
        Load load;
        if (entry.kind() == LOOSE) {
            load = new Load(Form.LOOSE, entry.key(), entry.stackLimit(), false, mode == RegionStorageMode.BOX_MIXED);
        } else if (pack && next == Stage.OVERFLOW && entry.kind() == PARTIAL_BOX) {
            load = loadFor(entry, false);
        } else {
            load = new Load(Form.SEALED_BOX, entry.key(), entry.stackLimit(), false, false);
        }
        var status = deposits.query(bin, pack ? BOX_ONLY : StoragePolicy.DEFAULT, load);
        if (status == Status.FULL && pack && entry.kind() == LOOSE && canUseLocalShell(bin)
                && deposits.snapshot(bin).counts().keySet().stream().anyMatch(ItemIdentity::isEmptyBox)) {
            return Status.AVAILABLE;
        }
        return status;
    }

    private Load loadFor(ClassificationManifest.Entry entry, boolean primary) {
        if (entry.kind() == LOOSE) {
            return new Load(Form.LOOSE, entry.key(), entry.stackLimit(), false, false, primary && plan.preprocessSourceBoxes());
        }
        if (!packedCredit.containsKey(entry.key())
                && (entry.kind() == PARTIAL_BOX || primary && entry.kind() == FULL_BOX)) {
            String material = entry.contents().keySet().iterator().next();
            return new Load(entry.kind() == FULL_BOX ? Form.FULL_BOX : Form.PARTIAL_BOX,
                    material, entry.contentLimits().get(material), primary && plan.preprocessSourceBoxes(), false);
        }
        return new Load(Form.SEALED_BOX, entry.key(), entry.stackLimit(), false, false);
    }

    private void readBin(ContainerTarget target, int count) {
        inspectBin(target, snapshot -> {
            if (availability(target) == Status.FULL) { reachable = true; return; }
            planBin(target, snapshot, count);
        });
    }

    private void inspectBin(ContainerTarget target, Consumer<CacheSnapshot> ready) {
        status = "核对存放空间 " + target.position();
        menu = new MinecraftStorageSession(client);
        inspectedBin = target;
        var read = storage.read(target, menu);
        run(new WarehouseVisit(context.navigation(), target, () -> read), false, result -> {
            try {
                var stock = context.workspace().warehouse();
                if (result.state() != TaskModuleState.SUCCEEDED || !read.hasFinalObservation()
                        || read.contents().isEmpty()) {
                    stock.recheck(target);
                    accessFailed = true;
                    if (result.unreachableTarget() != null) unreachableTargets.add(target.physicalPosition());
                    failedTargets.add(target.physicalPosition());
                    anomaly(target, "储存区盘点", result.state() == TaskModuleState.SUCCEEDED
                            ? "未收到容器库存明细" : result.message());
                    return;
                }
                var snapshot = CacheSnapshot.from(read.contents());
                stock.inspected(target, snapshot);
                ready.accept(snapshot);
            } finally {
                // A loan, a different destination or a full chest ends the visit.
                if (inspectedBin != null) closeMenu();
            }
        });
    }

    private void planBin(ContainerTarget target, CacheSnapshot snapshot, int count) {
        reachable = true;
        if (requireEmptyContainers() && !acceptsDeposit(target, snapshot)) {
            failedTargets.add(target.physicalPosition());
            anomaly(target, "存入", "箱内有其他物品，已跳过");
            return;
        }
        var entry = cargo.identity(key);
        var policy = packingPolicy(target);
        var capacity = new Bin(snapshot, policy);
        var quota = policy.ordered() ? capacity.quota(policy, key, entry.stackLimit()) : null;
        if (quota != null && quota.needsRepair()) {
            // Leave existing stock in place. Send anything that doesn't fit to the next destination.
            int free = entry.kind() == LOOSE ? quota.looseSpace() : quota.boxSpace();
            if (entry.kind() == PARTIAL_BOX && policy.partialBoxDestinationRef() != null) free = 0;
            if (free > 0) deposit(List.of(target), key, Math.min(count, free), true, ignored -> {});
            return;
        }
        if (entry.kind() != LOOSE) {
            if (entry.kind() == FULL_BOX && stage == Stage.PRIMARY) {
                int free = capacity.boxSpace(policy);
                if (free == 0) {
                    var half = exchangeCandidate(capacity, entry);
                    if (half != null) exchange(target, entry, half);
                    return;
                }
                int amount = Math.min(free, count);
                deposit(List.of(target), key, amount, true, moved -> {
                    if (moved == amount && amount < count) {
                        var fresh = deposits.snapshot(target);
                        if (fresh == null || exchangeCandidate(new Bin(fresh, policy), entry) != null) destination--;
                    }
                });
                return;
            }
            if (entry.kind() == PARTIAL_BOX && !packedCredit.containsKey(key)) {
                mergeOrStoreHalf(target, entry, capacity);
            } else {
                var bins = entry.kind() == PARTIAL_BOX && policy.partialBoxDestinationRef() != null
                        ? partials(policy) : List.of(target);
                int allowed = bins.contains(target) ? Math.min(count, capacity.boxSpace(policy)) : count;
                if (allowed > 0) deposit(bins, key, allowed, true, ignored -> {});
            }
            return;
        }
        int size = entry.stackLimit();
        int deficit = policy.mode() == StorageMode.PER_ITEM_MIXED ? looseDeficit(destinations, key, size) : count;
        if (deficit < 0) { unverifiedSpace = true; return; }
        int loose = capacity.looseSpace(policy, loadFor(entry, stage == Stage.PRIMARY), Math.min(count, deficit));
        if (loose > 0) {
            deposit(List.of(target), key, loose, true, moved -> {
                if (moved == loose) {
                    var fresh = deposits.snapshot(target);
                    if (count == moved) return;
                    if (fresh == null) {
                        destination--; // Re-read before committing the remainder to any receiver.
                        return;
                    }
                    packRemainder(target, new Bin(fresh, policy), policy, count - moved);
                }
            });
        } else packRemainder(target, capacity, policy, count);
    }

    private ClassificationManifest.Entry exchangeCandidate(Bin bin, ClassificationManifest.Entry full) {
        if (packedCredit.containsKey(full.key())) return null;
        var load = loadFor(full, true);
        return bin.receiver(load, full.contents().get(load.item()), true);
    }

    private void exchange(ContainerTarget target, ClassificationManifest.Entry full, ClassificationManifest.Entry half) {
        if (deferLoan(target)) return;
        if (context.inventory().backpackContents().orElseThrow().freeSlots() == 0) return;
        borrow(target, half.key(), () -> {
            status = "用同种满盒换出未满盒 " + target.position();
            deposit(List.of(target), full.key(), 1, false, accepted -> {
                if (accepted != 1) {
                    stopWithCargo("满盒未能换入 " + target.position());
                    return;
                }
                clearBorrowedBox();
                // The displaced stock is counted only when it reaches its own destination.
                delivered += units(full.key(), 1) - half.contents().values().iterator().next();
                continuing.put(half.key(), route);
                var updated = deposits.snapshot(target);
                if (updated != null && exchangeCandidate(new Bin(updated, target.storagePolicy()), full) != null) destination--;
            });
        });
    }

    private ClassificationManifest.Entry matchingHalf(Bin bin, ClassificationManifest.Entry incoming) {
        var load = loadFor(incoming, true);
        return bin.receiver(load, incoming.contents().get(load.item()), false);
    }

    private void mergeOrStoreHalf(ContainerTarget target, ClassificationManifest.Entry incoming, Bin binHere) {
        String item = incoming.contents().keySet().iterator().next();
        if (!failedPlacementTargets.contains(target.physicalPosition())
                && matchingHalf(binHere, incoming) != null) {
            if (deferLoan(target)) return;
            finishHalfSurvey(target, incoming, Map.of(target, target));
            return;
        }
        if (stage == Stage.PRIMARY && plan.preprocessSourceBoxes()
                && target.storagePolicy().mode() == StorageMode.MIXED
                && !failedPlacementTargets.contains(target.physicalPosition())) {
            int space = binHere.looseSpace(target.storagePolicy(), loadFor(incoming, true),
                    incoming.contents().get(item));
            if (space > 0) {
                stage = null;
                continuing.put(key, route);
                unpack(incoming, space, context.inventory().backpackContents().orElseThrow(), null);
                return;
            }
        }
        var owners = new LinkedHashMap<ContainerTarget, ContainerTarget>();
        for (var bin : destinations.subList(destination - 1, destinations.size())) {
            if (!packsAt(bin) || failedTargets.contains(bin.physicalPosition())
                    || failedPlacementTargets.contains(bin.physicalPosition())) continue;
            owners.putIfAbsent(bin, bin);
            var policy = packingPolicy(bin);
            if (policy.partialBoxDestinationRef() != null) {
                for (var outside : partials(policy)) owners.putIfAbsent(outside, bin);
            }
        }
        var unread = owners.keySet().stream().filter(this::needsInspection).toList();
        if (!unread.isEmpty() && deferLoan(unread.getFirst())) return;
        inspectMissing(unread, "查找同种半盒", failed -> {
            owners.keySet().removeAll(failed);
            finishHalfSurvey(target, incoming, owners);
        });
    }

    private boolean needsInspection(ContainerTarget bin) {
        return deposits.snapshot(bin) == null || context.workspace().warehouse().advice(bin).checkBeforeRelying();
    }

    private void inspectMissing(List<ContainerTarget> unread, String purpose, Consumer<Set<ContainerTarget>> done) {
        if (unread.isEmpty()) {
            done.accept(Set.of());
            return;
        }
        var scan = warehouse.stocktakeBestEffort(unread);
        run(scan, false, result -> {
            var failed = new HashSet<ContainerTarget>();
            for (var failure : scan.failures()) {
                failed.add(failure.target());
                anomaly(failure.target(), purpose, failure.reason());
            }
            done.accept(failed);
        });
    }

    private void finishHalfSurvey(ContainerTarget target, ClassificationManifest.Entry incoming,
            Map<ContainerTarget, ContainerTarget> owners) {
        String material = incoming.contents().keySet().iterator().next();
        int limit = incoming.contentLimits().get(material);
        var pack = context.inventory().backpackContents().orElseThrow();
        // Keep room both to recover the carried shell and to borrow the receiving box.
        int slots = pack.boxes().stream().filter(b -> !b.locked() && b.key().equals(incoming.key()))
                .mapToInt(b -> Math.min(pack.cargoFreeSlots() + (b.count() == 1 && b.slot() >= 9 ? 1 : 0),
                        pack.freeSlots() - (b.count() == 1 ? 1 : 2)))
                .min().orElse(-1);
        int capacity = slots < 0 ? 0 : stackSlack(pack, cargo.identity(material)) + slots * limit;
        for (var candidate : owners.entrySet()) {
            var origin = candidate.getKey();
            var snapshot = deposits.snapshot(origin);
            if (snapshot == null) continue;
            var sourcePolicy = origin.storagePolicy();
            if (sourcePolicy.ordered() && WarehouseQuota.inspect(snapshot, sourcePolicy,
                    material, limit).needsRepair()) continue;
            var receiver = matchingHalf(new Bin(snapshot, sourcePolicy), incoming);
            if (receiver == null) continue;
            if (deferLoan(origin)) return;
            if (capacity <= 0) {
                anomaly(origin, "合盒", "背包缺少拆装与回收空间，本次整盒存放");
                break;
            }
            int amount = fitting(receiver, material, limit, Math.min(capacity, incoming.contents().get(material)));
            if (amount == 0) continue;
            var owner = candidate.getValue();
            // A full box must go back to formal storage, even if its receiver came from outside.
            if (!owner.physicalPosition().equals(origin.physicalPosition())
                    && amount + receiver.contents().get(material) == StoragePackingPlanner.BOX_SLOTS * limit) {
                var formal = deposits.snapshot(owner);
                if (formal == null || formal.occupiedSlots() == formal.slots()) continue;
                if (owner.storagePolicy().ordered() && WarehouseQuota.inspect(formal,
                        owner.storagePolicy(), material, limit).boxSpace() == 0) continue;
            }
            workBox(owner, incoming.key(), Map.of(material, amount), true, work -> {
                int moved = work.moved().getOrDefault(material, 0);
                if (moved == 0) { stopWithCargo("合盒未取出物品，已收回潜影盒"); return; }
                String remainder = work.recovered().actualBoxItemKey();
                if (stage == Stage.PRIMARY && !ItemIdentity.isEmptyBox(remainder)) continuing.put(remainder, route);
                if (stage == Stage.OVERFLOW) {
                    if (!ItemIdentity.isEmptyBox(remainder)) overflowProgress.put(remainder, overflowIndex);
                    overflowProgress.put(material, overflowIndex);
                }
                key = material;
                fill(owner, origin, receiver, packingPolicy(owner), moved);
            });
            return;
        }
        var policy = packingPolicy(target);
        var bins = policy.partialBoxDestinationRef() == null ? List.of(target) : partials(policy);
        if (policy.ordered() && bins.contains(target)) {
            var snapshot = deposits.snapshot(target);
            if (snapshot == null || WarehouseQuota.inspect(snapshot, policy, key, 1).boxSpace() == 0) return;
        }
        deposit(bins, key, 1, true, moved -> {
            if (moved > 0) stage = null; // A second identical incoming box can now fill this one.
        });
    }

    private boolean deferLoan(ContainerTarget origin) {
        if (failedReceivers.contains(origin)) return true;
        if (stage == Stage.RANGE) return false;
        if (deferDelivery()) {
            supplies.put(key, stand(origin));
            return true;
        }
        if (stand(origin).equals(approvedSupply) || stand(origin).equals(here())
                || stopping || packedCredit.containsKey(key)) return false;
        supplies.put(key, stand(origin));
        stage = null;
        status = "核对后的借盒位置已变化，重新安排运输";
        return true;
    }

    private boolean canUseLocalShell(ContainerTarget target) {
        return !requireEmptyContainers() && (routing.range() == null || routing.range().allowsEmptyBoxSource(target));
    }

    private void packRemainder(ContainerTarget target, Bin bin, StoragePolicy policy,
            int remaining) {
        if (failedPlacementTargets.contains(target.physicalPosition())) return;
        int limit = cargo.identity(key).stackLimit();
        if (remaining == 0) return;
        int deficit = policy.mode() == StorageMode.PER_ITEM_MIXED ? looseDeficit(destinations, key, limit) : 0;
        if (deficit < 0) { unverifiedSpace = true; return; }
        int packable = StoragePackingPlanner.perItemPackingAmount(remaining, 0, deficit);
        if (packable == 0) return;
        var partial = Optional.ofNullable(!routing.refillExisting() || failedReceivers.contains(target) ? null :
                bin.receiver(new Load(Form.LOOSE, key, limit, false, regionMode == RegionStorageMode.BOX_MIXED), packable, false));
        if (partial.isEmpty() && partialsFirst) return;
        if (partial.isEmpty() && regionMode != RegionStorageMode.NORMAL && canUseLocalShell(target)) {
            partial = bin.emptyBox();
        }
        if (partial.isPresent()) {
            if (deferLoan(target)) return;
            fill(target, target, partial.get(), policy, packable);
            return;
        }
        if (shellsFirst) return;
        if (policy.partialBoxDestinationRef() != null) {
            if (deferDelivery()) {
                expectBox(target, policy);
                return;
            }
            if (backpack().keySet().stream().noneMatch(k -> cargo.identity(k).kind() == EMPTY_BOX)
                    && blockedLoan()) return;
            var outside = partials(policy);
            var unread = outside.stream().filter(this::needsInspection).toList();
            inspectMissing(unread, "未满盒点", failed -> {
                for (var source : outside) {
                    if (failed.contains(source)) continue;
                    var snapshot = deposits.snapshot(source);
                    if (snapshot == null) continue;
                    var donor = Optional.ofNullable(new Bin(snapshot, source.storagePolicy())
                            .receiver(new Load(Form.LOOSE, key, limit, false, false), packable, false));
                    if (donor.isPresent() && !failedReceivers.contains(source)) {
                        if (!deferLoan(source)) fill(target, source, donor.get(), policy, packable);
                        return;
                    }
                }
                newBox(target, policy, packable);
            });
        } else newBox(target, policy, packable);
    }

    private static int fitting(ClassificationManifest.Entry box, String key, int size, int wanted) {
        return Math.min(wanted, WarehouseStoragePlan.room(box, new Load(Form.LOOSE, key, size, false, true)));
    }

    private void newBox(ContainerTarget target, StoragePolicy policy, int amount) {
        int size = cargo.identity(key).stackLimit();
        var stock = deposits.snapshot(target);
        if (stock == null) return;
        int full = StoragePackingPlanner.BOX_SLOTS * size;
        if (policy.partialBoxDestinationRef() == null || amount >= full) {
            if (new Bin(stock, policy).newBoxes(policy, amount, full) == 0) return;
        } else if (!policy.allowPartialBoxes()) return;
        for (String held : backpack().keySet()) {
            if (cargo.identity(held).kind() != EMPTY_BOX) continue;
            var origins = collectedShells.get(held);
            if (origins != null && !origins.isEmpty()) {
                if (deferDelivery()) return;
                borrowedFrom = origins.removeFirst();
                borrowedKey = held;
                borrowedSourceShell = cargo.sources.containsKey(borrowedFrom);
            }
            fill(target, null, cargo.identity(held), policy, amount);
            return;
        }
        // A missing receiver changes the manifest. Return even during the final delivery
        // pass: neither a stale half-box stop nor a delivery authorizes a warehouse trip.
        if (blockedLoan()) return;
        if (!requestShell(target)) {
            var store = context.workspace().cleanupPolicy().emptyBoxWarehouse();
            packingFailure = routing.range() != null ? "缺少可用空盒，请补充空潜影盒或配置空盒来源"
                    : store != null && store.enabled() ? "空盒仓库没有可用空盒" : "没有可用空潜影盒";
            if (storageRequired()) {
                stopWithCargo(packingFailure + "，目标箱 " + target.position());
                return;
            }
            anomaly(target, "打包", packingFailure);
            return;
        }
        if (returning && !carryOver.contains(key) && hasPendingCargo() && !stopping && !yieldRequested) {
            // A previously viable receiver vanished. Reopen the refill comparison once
            // for this balance, even if the original route was already on its return leg.
            returning = false;
        }
        if (!deferDelivery()) {
            stage = null;
            status = "装盒需求发生变化，按剩余货物重新安排补给";
        }
    }

    // Recovery releases the packing site. A sealed shipment may travel later if the
    // next supply stop is closer and keeping it leaves room for another loan.
    private boolean continuePacking(ContainerTarget target, StoragePolicy policy,
            ClassificationManifest.Entry packed, int moved, int remaining) {
        if (stage != Stage.PRIMARY || stopping || yieldRequested || !returning
                || moved <= 0 || remaining <= 0 || packed.kind() != FULL_BOX
                || packedCredit.containsKey(packed.key()) || policy.partialBoxDestinationRef() == null
                || context.inventory().backpackContents().orElseThrow().freeSlots() == 0) return false;
        var sealed = new Load(Form.SEALED_BOX, packed.key(), packed.stackLimit(), false, false);
        if (deposits.query(target, policy, sealed) != Status.AVAILABLE) return false;
        if (WarehouseTrips.firstBefore(here(), partials(policy), List.of(stand(target))) == null) return false;

        // The box is in the backpack, not delivered. Retain the exact zone and
        // count only the newly packed units when its deposit is confirmed.
        packedCredit.put(packed.key(), Map.of(key, moved));
        continuing.put(packed.key(), new WarehouseCatalog.Route(route.zoneIndex(),
                destinations.subList(destination - 1, destinations.size()), route.localOverflow(), route.next()));
        clearBorrowedBox();
        destination--;
        status = "满盒已收回，先在附近处理余货";
        return true;
    }

    private boolean samePackingRange(String item) {
        var entry = cargo.identity(item);
        if (!readyThisPass(item) || entry.kind() != LOOSE || !reachedSegment(entry)) return false;
        if (stage == Stage.RANGE) return true;
        if (stage == Stage.UNMATCHED) {
            return !overflowProgress.containsKey(item) && itemRoute(entry).targets().isEmpty();
        }
        if (stage != Stage.OVERFLOW || !Objects.equals(overflowProgress.get(item), overflowIndex)) return false;
        var fallback = routing.fallbacks(itemRoute(entry));
        return overflowIndex < fallback.size()
                && fallback.get(overflowIndex).equals(routing.fallbacks(route).get(overflowIndex));
    }

    private Map<String, Integer> packingBatch(ContainerTarget origin, ClassificationManifest.Entry box, int amount) {
        if (regionMode != RegionStorageMode.BOX_MIXED) return Map.of(key, amount);
        var offered = new LinkedHashMap<String, Integer>();
        offered.put(key, amount);
        backpack().forEach((item, count) -> {
            if (!item.equals(key) && samePackingRange(item)) offered.put(item, count);
        });
        var limits = new HashMap<String, Integer>();
        offered.keySet().forEach(item -> limits.put(item, cargo.identity(item).stackLimit()));
        return WarehouseStoragePlan.fittingBatch(origin == null ? null : deposits.snapshot(origin), box, offered, limits);
    }

    private void fill(ContainerTarget target, ContainerTarget origin, ClassificationManifest.Entry box,
            StoragePolicy policy, int available) {
        int size = cargo.identity(key).stackLimit();
        int amount = fitting(box, key, size, available);
        if (amount == 0) return;
        if (policy.ordered() && origin != null && !origin.physicalPosition().equals(target.physicalPosition())
                && box.contents().getOrDefault(key, 0) + amount == StoragePackingPlanner.BOX_SLOTS * size) {
            var formal = deposits.snapshot(target);
            if (formal == null || WarehouseQuota.inspect(formal, policy, key, size).boxSpace() == 0) return;
        }
        String material = key;
        var batch = packingBatch(origin, box, amount);
        if (!batch.containsKey(material)) return;
        Runnable pack = () -> workBox(target, box.key(), batch, false, work -> {
            String packed = work.recovered().actualBoxItemKey();
            refresh(false);
            var result = cargo.identity(packed);
            int moved = work.moved().getOrDefault(material, 0);
            int total = work.moved().values().stream().mapToInt(Integer::intValue).sum();
            if (continuePacking(target, policy, result, moved, available - moved)) return;
            var bins = result.kind() == PARTIAL_BOX && policy.partialBoxDestinationRef() != null
                    ? partials(policy) : List.of(target);
            boolean range = stage == Stage.RANGE;
            if (range) {
                packedCredit.put(packed, work.moved());
                if (borrowedFrom == null && box.kind() == EMPTY_BOX && !work.moved().isEmpty())
                    removeRemaining(box.key(), 1);
            }
            var shipment = new LinkedHashMap<String, Integer>();
            shipment.put(packed, 1);
            // Keep shells available until the last loose item is packed. Reuse this visit
            // only when the empty boxes cannot displace the recovered shipment.
            if (depositShells() && target.equals(plan.destinations().getFirst().target())
                    && rangeRemaining.entrySet().stream().allMatch(e -> ItemIdentity.isEmptyBox(e.getKey())
                            || e.getValue().equals(work.moved().get(e.getKey())))) {
                var shells = cargoShells(backpack());
                var stock = deposits.snapshot(target);
                int shellCount = shells.values().stream().mapToInt(Integer::intValue).sum();
                if (stock != null && stock.slots() - stock.occupiedSlots() > shellCount)
                    shipment.putAll(shells);
            }
            var transfer = depositRange(bins, shipment, range);
            run(transfer, false, receipt -> {
                clearBorrowedBox();
                if (transfer.confirmed().getOrDefault(packed, 0) > 0) {
                    if (!range) delivered += total;
                    if (delivery != null && material.equals(delivery.id())) confirmedDelivery += moved;
                    work.moved().keySet().forEach(item -> {
                        supplies.remove(item);
                        needsShell.remove(item);
                    });
                    if (moved > 0 && moved < available) destination--;
                } else {
                    // Keep the physical box intact through the remaining destinations and tiers.
                    // Existing contents of a borrowed partial are not a new delivery.
                    packedCredit.put(packed, work.moved());
                    if (stage == Stage.OVERFLOW) overflowProgress.put(packed, overflowIndex);
                    partialsFirst = false;
                    packingFailure = requireEmptyContainers() ? "没有可用空箱存入装好的潜影盒" : "装好的潜影盒未能存入";
                    anomaly(target, "打包", packingFailure);
                    // A short fill leaves two loads. Neither should restart at the rejected location.
                    if (moved < available && destination == destinations.size() && segmentEnd == orderedBins.size()) {
                        if (stage == Stage.OVERFLOW && overflowIndex + 1 < routing.fallbacks(route).size()) {
                            overflowProgress.put(material, overflowIndex + 1);
                        } else if (stage == Stage.OVERFLOW || stage == Stage.UNMATCHED) {
                            rejected.put(material, packingFailure);
                        }
                    }
                    key = packed;
                }
            });
        });
        if (origin == null) pack.run(); else borrow(origin, box.key(), pack);
    }

    // Check before visiting the supply warehouse and again after walking there.
    private boolean blockedLoan() {
        if (context.inventory().backpackContents().orElseThrow().freeSlots() > 0) return false;
        waitingForSpace.add(key);
        stage = null;
        status = "借盒需要空位，先送其他货物";
        return true;
    }

    private void borrow(ContainerTarget source, String box, Runnable next) {
        context.inventory().observe();
        if (blockedLoan()) return;
        if (!boxOperationsAvailable(box)) return;
        var pending = cargo.sources.get(source);
        boolean sourceShell = pending != null && pending.getOrDefault(box, 0) > 0 && cargo.identity(box).kind() == EMPTY_BOX;
        status = "借出潜影盒 " + box + "，位置 " + source.position();
        var action = warehouse.withdrawBox(source, box);
        run(action, phase == Phase.LOADING, result -> {
            if (result.state() == TaskModuleState.SUCCEEDED) {
                if (sourceShell) pending.put(box, pending.get(box) - 1);
                borrowedFrom = source;
                borrowedKey = box;
                borrowedSourceShell = sourceShell;
                next.run();
            } else if (context.inventory().observe().isPresent() && blockedLoan()) {
                // A pickup during the approach can fill the last slot after the loan was planned.
                return;
            } else if (sourceShell) {
                failedBoxSources.add(source);
                String reason = box + " 实收 0/1，" + result.message();
                if (!action.interactionStarted() || stopping) {
                    anomaly(source, "借盒", reason + "，" + reconcileSource(source, box, 0, null));
                } else {
                    var scan = warehouse.stocktakeBestEffort(List.of(source));
                    run(scan, false, checked -> {
                        var snapshot = scan.successfulCount() == 1 ? warehouses.lastSlotRead(context, source).orElse(null) : null;
                        anomaly(source, "借盒", reason + "，" + reconcileSource(source, box, 0, snapshot));
                    });
                }
                if (!stopping) destination--;
            } else {
                packingFailure = "未能借到潜影盒";
                anomaly(source, "借盒", result.message());
                if (!stopping && failedReceivers.add(source)) {
                    var scan = warehouse.stocktakeBestEffort(List.of(source));
                    run(scan, false, checked -> {
                        if (scan.successfulCount() == 0) {
                            failedTargets.add(source.physicalPosition());
                        } else {
                            var read = deposits.snapshot(source);
                            if (read != null && !read.counts().containsKey(box)) failedReceivers.remove(source);
                        }
                        supplies.remove(key);
                        needsShell.remove(key);
                        stage = null;
                    });
                }
            }
        });
    }

    private void workBox(ContainerTarget anchor, String box, Map<String, Integer> items, boolean withdraw,
            Consumer<ClassificationBoxWork> done) {
        if (!boxOperationsAvailable(box)) return;
        status = "拆装潜影盒 " + box + "，操作位置 " + anchor.position();
        var site = placement.apply(anchor);
        if (routing.range() != null && routing.range().packingArea() != null) {
            site = new PlacementConstraints(site.dimensionId(), site.anchor(),
                    ShulkerOperationsPort.SiteSearchScope.SPECIFIED_AREA, routing.range().packingArea(),
                    new ShulkerOperationsPort.FallbackPolicy(List.of()), site.siteScoreOrder(), site.standBeforePlace(),
                    site.requireSameLevelRecoveryStand(), site.avoidEntities(), site.avoidDroppedItems(),
                    site.reselectOnPreClickInvalid(), site.reservedStandPositions(), site.forbiddenPositions());
        }
        var work = new ClassificationBoxWork(context, moves, boxes, site, box, items, withdraw);
        run(work, phase == Phase.LOADING, result -> {
            if (work.recovered() != null && borrowedFrom != null) borrowedKey = work.recovered().actualBoxItemKey();
            if (work.recovered() != null && result.state() == TaskModuleState.SUCCEEDED) done.accept(work);
            else if (stopping && work.recovered() == null && result.state() == TaskModuleState.SUCCEEDED) stage = null;
            else if (!stopping && work.placementFailedBeforePlacing()) {
                context.inventory().observe();
                if (backpack().getOrDefault(box, 0) == 0) stopWithCargo(result.message());
                else if (borrowedFrom != null) returnUnplacedBox(anchor, result.message());
                else if (!withdraw && cargo.identity(box).kind() == EMPTY_BOX) {
                    skipPlacement(anchor, result.message() + "，空盒留在背包");
                } else stopWithCargo(result.message());
            } else stopWithCargo(result.message());
        });
    }

    private void returnUnplacedBox(ContainerTarget target, String reason) {
        var origin = borrowedFrom;
        String box = borrowedKey;
        status = reason + "，归还借盒到 " + origin.position();
        var range = moves.deposit(List.of(origin), Map.of(box, 1), (request, receipt) -> {
            if (receipt.state() == TaskModuleState.SUCCEEDED && receipt.unconfirmed().isEmpty()
                    && request.transferred().getOrDefault(box, 0) == 1) {
                if (borrowedSourceShell) cargo.sources.get(origin).merge(box, 1, Math::addExact);
                clearBorrowedBox();
            }
        });
        run(range, false, result -> {
            if (borrowedFrom != null || result.state() != TaskModuleState.SUCCEEDED) {
                finish(reason + "，借盒未能归还 " + origin.position(), Map.of(), true);
            } else if (stopping) {
                finish(reason + "，借盒已归还 " + origin.position(), Map.of(), true);
            } else {
                skipPlacement(target, reason + "，借盒已归还");
            }
        });
    }

    private boolean storageRequired() {
        return stage == Stage.RANGE || (stage == Stage.UNMATCHED || stage == Stage.OVERFLOW)
                && regionMode != RegionStorageMode.NORMAL;
    }

    private void skipPlacement(ContainerTarget target, String reason) {
        if (storageRequired()) {
            stopWithCargo("无法放置潜影盒，" + reason);
            return;
        }
        failedPlacementTargets.add(target.physicalPosition());
        packingFailure = "无法放置潜影盒";
        anomaly(target, "放盒", reason + "，本轮跳过此处放盒");
    }

    private void clearBorrowedBox() {
        borrowedFrom = null;
        borrowedKey = null;
        borrowedSourceShell = false;
    }

    private boolean boxOperationsAvailable(String box) {
        if (boxes != null) return true;
        stopWithCargo("缺少共用潜影盒操作，无法拆装 " + box);
        return false;
    }

    private List<ContainerTarget> partials(StoragePolicy policy) {
        var ref = ResourceReference.parse(policy.partialBoxDestinationRef());
        if (ref.type() == ResourceType.COORDINATE) {
            var point = context.coordinates().get(ref.uuid());
            if (point == null || !CacheLocations.inCurrentDimension(context, point)) {
                throw new IllegalStateException("未满盒点不存在或维度不符 " + ref.encode());
            }
            WarehouseLocations.partialBoxPoint(context, ref);
        }
        return facility(ref);
    }

    private List<CacheLocations.Location> range(ResourceReference ref) {
        return ranges.computeIfAbsent(ref, id -> warehouse.resolveRange(id).stream().filter(location ->
                sources.stream().noneMatch(source -> source.physicalPosition()
                        .equals(location.target().physicalPosition()))).toList());
    }

    private List<ContainerTarget> facility(ResourceReference ref) {
        if (ref == null) return List.of();
        return facilities.computeIfAbsent(ref, id -> {
            if (id.type() == ResourceType.REGION && !context.regions().containsKey(id.uuid())
                    || id.type() == ResourceType.COORDINATE && !context.coordinates().containsKey(id.uuid())) {
                anomaly(anchor(), "目的地 " + id.encode(), "位置不存在");
                return List.of();
            }
            var scan = CacheLocations.scan(context, id, TemporaryContainerResolver.TYPES, 1_000_000, true);
            if (!scan.succeeded()) {
                anomaly(anchor(), "目的地 " + id.encode(), scan.message());
                return List.of();
            }
            return scan.containers().stream().filter(t -> sources.stream()
                    .noneMatch(s -> s.physicalPosition().equals(t.physicalPosition()))).toList();
        });
    }

    private boolean fullOrSplitBox(String item) {
        return cargo.identity(item).kind() == FULL_BOX || splitRemainders.contains(item);
    }

    private int unpackCapacity(ClassificationManifest.Entry incoming, BackpackModule.Contents pack) {
        int slots = unpackSlots(incoming, pack);
        if (slots < 0) return 0;
        String material = incoming.contents().keySet().iterator().next();
        return slots * incoming.contentLimits().get(material) + stackSlack(pack, cargo.identity(material));
    }

    // Only split the incoming box after this zone has exhausted intact deposits and exchanges.
    private boolean supplyLooseSlots() {
        if (!fullOrSplitBox(key) || packedCredit.containsKey(key)) return false;
        var incoming = cargo.identity(key);
        String material = incoming.contents().keySet().iterator().next();
        int limit = incoming.contentLimits().get(material);
        for (var target : destinations) {
            if (!target.storagePolicy().ordered() || failedTargets.contains(target.physicalPosition())
                    || failedPlacementTargets.contains(target.physicalPosition())) continue;
            var stock = deposits.snapshot(target);
            if (stock == null) continue;
            var quota = WarehouseQuota.inspect(stock, target.storagePolicy(), material, limit);
            if (quota.boxSpace() > 0 || quota.looseSpace() == 0) continue;
            if (deferDelivery()) {
                // Retry after this load's direct stops, before refilling the backpack.
                carryOver.add(key);
                status = "先送完本趟直送货物，再拆满盒补散货";
                return true;
            }
            int capacity = unpackCapacity(incoming, context.inventory().backpackContents().orElseThrow());
            stage = null;
            if (capacity == 0) {
                waitingForSpace.add(key);
                status = "拆盒和收盒需要空位，先送其他货物";
                return true;
            }
            int amount = Math.min(incoming.contents().get(material), Math.min(quota.looseSpace(), capacity));
            continuing.put(key, route);
            unpackAt(target, incoming, Map.of(material, amount), true);
            return true;
        }
        return false;
    }

    private void advanceStage(int count) {
        if (partialsFirst) {
            // Reuse the reads from the first pass. Only now may an empty shell be filled.
            partialsFirst = false;
            destination = 0;
            return;
        }
        if (shellsFirst) {
            shellsFirst = false;
            destination = 0;
            return;
        }
        if (segmentEnd < orderedBins.size()) {
            enterRange(stage, orderedBins, segmentMode, segmentEnd);
            return;
        }
        if (stage == Stage.RANGE) {
            stopWithCargo("存货未完成，" + remainderFailure() + "，剩余 " + key + " × " + count);
            return;
        }
        if (stage == Stage.PRIMARY && !unverifiedSpace && supplyLooseSlots()) return;
        if (stage == Stage.PRIMARY && route.next() != null) {
            if (cargo.identity(key).kind() == EMPTY_BOX) {
                route = route.next();
                enter(Stage.PRIMARY, route.targets());
            } else {
                continuing.put(key, route.next());
                stage = null;
            }
            return;
        }
        if (stage == Stage.UNMATCHED) {
            if (routing.unmatched() == null) rejectDelivery(count, "未配置" + labels.unmatched());
            else if (regionMode == RegionStorageMode.BOX_PURE && cargo.identity(key).kind() == MIXED_BOX) {
                rejectDelivery(count, labels.unmatched() + "只收纯盒，混装盒原盒退回");
            } else rejectDelivery(count, labels.unmatched() + remainderFailure());
            return;
        }
        if (stage == Stage.PRIMARY && cargo.identity(key).kind() != EMPTY_BOX && deferDelivery()) {
            // A short receipt without evidence of a full bin only routes this
            // balance to overflow. Fresh stock must get its own category attempt.
            if (unverifiedSpace) carryOver.add(key);
            if (!routing.fallbacks(route).isEmpty()) overflowProgress.put(key, 0);
            return;
        }
        int next = stage == Stage.OVERFLOW ? overflowIndex + 1 : 0;
        if (next >= routing.fallbacks(route).size()) {
            rejectDelivery(count, next == 0 ? "未配置溢出目的地" : "溢出目的地" + remainderFailure());
            return;
        }
        if (stage == Stage.OVERFLOW && packingFailure == null) {
            anomaly(destinations.isEmpty() ? anchor() : destinations.getLast(),
                    "溢出位置 " + next, remainderFailure() + "，剩余 " + key + " × " + count);
        }
        enterOverflow(next);
    }

    private String remainderFailure() {
        if (regionMode == RegionStorageMode.BOX_PURE && cargo.identity(key).kind() == MIXED_BOX) {
            return "只收纯盒，无法接收混装盒";
        }
        if (packingFailure != null) return packingFailure;
        if (requireEmptyContainers()) return "没有可用空箱，已跳过非空或无法使用的目的箱";
        if (destinations.isEmpty() || accessFailed && !reachable) return "没有可用容器";
        return unverifiedSpace ? "余量未能存入" : "没有可用空间";
    }

    private void rejectDelivery(int count, String reason) {
        if (cargo.identity(key).kind() == EMPTY_BOX) {
            returnCargo(Map.of(key, count), reason);
            return;
        }
        rejected.put(key, reason);
        stage = null;
        status = "本趟送完后统一退回 " + key;
    }

    private void deposit(List<ContainerTarget> bins, String item, int count, boolean delivery, Consumer<Integer> done) {
        var range = depositRange(bins, Map.of(item, count), delivery);
        run(range, false, result -> done.accept(range.confirmed().getOrDefault(item, 0)));
    }

    private WarehouseDepositRange<MinecraftContainerModule.StorageRequest> depositRange(
            List<ContainerTarget> bins, Map<String, Integer> items, boolean delivery) {
        if (delivery && requireEmptyContainers()) {
            return new WarehouseDepositRange<>(context.navigation(), bins, items, true, EmptyContainerDeposit::new,
                    (visit, result) -> {
                        moves.observe(visit, result);
                        settleDeposit(visit, result, true);
                    });
        }
        if (bins.size() == 1 && bins.getFirst().equals(inspectedBin)) {
            var request = storage.transfer(inspectedBin, items, false, menu);
            if (inspectedBin.storagePolicy().ordered()) request.useTargetLayout();
            inspectedBin = null;
            return new WarehouseDepositRange<>(bins, items, true, (target, remaining) -> request, (visit, result) -> {
                closeMenu();
                moves.observe(visit, result);
                settleDeposit(visit, result, delivery);
            });
        }
        return moves.deposit(bins, items, (request, result) -> settleDeposit(request, result, delivery));
    }

    private boolean acceptsDeposit(ContainerTarget target, CacheSnapshot stock) {
        var position = context.workspace().warehouse().position(target);
        if (!CheckedDeposit.accepts(stock.counts(), ownDeposits.getOrDefault(position, Map.of()))) return false;
        // Items taken away since the previous visit are no longer ours to match.
        ownDeposits.put(position, new HashMap<>(stock.counts()));
        return true;
    }

    // Packing can take us away from the inspected bin. Check again in the very menu used to write.
    private final class EmptyContainerDeposit implements MinecraftContainerModule.StorageRequest {
        private final MinecraftStorageSession session = new MinecraftStorageSession(client);
        private final Map<String, Integer> wanted;
        private MinecraftContainerModule.StorageRequest request;
        private boolean writing;
        private boolean stopped;
        private TaskModuleResult terminal;

        EmptyContainerDeposit(ContainerTarget target, Map<String, Integer> wanted) {
            this.wanted = wanted;
            request = storage.read(target, session);
        }

        public ContainerTarget target() { return request.target(); }
        public List<ItemStack> contents() { return request.contents(); }
        public boolean hasFinalObservation() { return request.hasFinalObservation(); }
        public Map<String, Integer> transferred() { return request.transferred(); }
        public Map<String, Integer> remaining() { return writing ? request.remaining() : wanted; }
        public TaskModuleResult start() { return tick(); }

        public TaskModuleResult tick() {
            if (terminal != null) return terminal;
            try {
                var result = request.tick();
                if (!writing && !stopped && result.state() == TaskModuleState.SUCCEEDED) {
                    var slots = contents();
                    if (!hasFinalObservation() || slots.isEmpty())
                        return terminal = TaskModuleResult.failed("未能核对目的箱内容");
                    if (!acceptsDeposit(target(), CacheSnapshot.from(slots)))
                        return terminal = TaskModuleResult.failed("箱内有其他物品，已跳过");
                    // A lost menu would make transfer open a new, unchecked container.
                    var type = session.begin(target());
                    if (type == null || !session.retain(target(), type))
                        return terminal = TaskModuleResult.failed("核对后目的箱已关闭，已跳过");
                    request = storage.transfer(target(), wanted, false, session);
                    if (target().storagePolicy().ordered()) request.useTargetLayout();
                    writing = true;
                    result = request.start();
                }
                if (ClassificationTransfers.pending(result)) return result;
                return terminal = result;
            } catch (RuntimeException error) {
                session.close();
                throw error;
            } finally {
                if (terminal != null) session.close();
            }
        }

        public void requestStop() { stopped = true; request.requestStop(); }
        public void cancel() { requestStop(); }
        public boolean safeToStop() { return terminal != null || request.safeToStop(); }
    }

    private void settleDeposit(MinecraftContainerModule.StorageRequest request, TaskModuleResult result, boolean delivery) {
        status = "存入 " + request.transferred() + "，位置 " + request.target().position();
        var position = delivery && routing.range() != null
                ? context.workspace().warehouse().position(request.target()) : null;
        if (delivery) request.transferred().forEach((item, n) -> {
            if (this.delivery != null && item.equals(this.delivery.id())) confirmedDelivery += n;
            if (n <= 0) return;
            if (position == null) delivered += units(item, n);
            else {
                ownDeposits.computeIfAbsent(position, ignored -> new HashMap<>()).merge(item, n, Math::addExact);
                delivered += recordRange(item, n, position);
            }
        });
        if (result.state() == TaskModuleState.FAILED) {
            accessFailed = true;
            if (result.unconfirmed().isEmpty()) {
                if (result.unreachableTarget() != null) unreachableTargets.add(request.target().physicalPosition());
                failedTargets.add(request.target().physicalPosition());
                anomaly(request.target(), "存入", result.message());
            }
        } else {
            reachable = true;
            var remaining = request.remaining();
            if (delivery && remaining.values().stream().anyMatch(n -> n > 0)) {
                boolean stillFits = !request.hasFinalObservation() || request.contents().stream()
                        .anyMatch(stack -> stack.isEmpty() || remaining.getOrDefault(MinecraftItemIdentity.key(stack), 0) > 0
                                && stack.getCount() < stack.getMaxStackSize());
                if (stillFits) {
                    unverifiedSpace = true;
                    anomaly(request.target(), "存入", "余量未存入，无法确认该箱已满");
                }
            }
        }
    }

    private void removeRemaining(String item, int count) {
        rangeRemaining.computeIfPresent(item, (key, left) -> left > count ? left - count : null);
    }

    // Attribute one recovered box to its new contents even if the first bin refused it.
    private long recordRange(String item, int count, BlockPosition destination) {
        var packed = packedCredit.remove(item);
        long units = 0;
        if (packed != null) {
            packed.forEach((key, n) -> recordUnits(key, n, destination));
            units = packed.values().stream().mapToLong(Integer::longValue).sum();
            count--;
        }
        if (count > 0) recordUnits(item, count, destination);
        return units + count;
    }

    private void recordUnits(String item, int count, BlockPosition destination) {
        if (destination == null) rangeUnconfirmed.merge(item, count, Math::addExact);
        else {
            rangeConfirmed.merge(item, count, Math::addExact);
            confirmedByContainer.computeIfAbsent(destination, ignored -> new LinkedHashMap<>())
                    .merge(item, count, Math::addExact);
        }
        removeRemaining(item, count);
    }

    private long units(String item, int count) {
        var entry = cargo.identity(item);
        long perBox = Math.max(1L, entry.contents().values().stream().mapToLong(Integer::longValue).sum());
        // The credit belongs to one recovered box, even if another box has identical contents.
        var credit = packedCredit.remove(item);
        return credit == null ? perBox * count
                : credit.values().stream().mapToLong(Integer::longValue).sum() + perBox * (count - 1);
    }

    private void returnCargo(Map<String, Integer> items, String reason) {
        stage = null;
        var range = moves.deposit(sources, items, (request, result) -> {
            status = "退回" + labels.source() + " " + request.target().position();
            request.transferred().forEach((k, n) -> {
                returned.merge(k, n, Math::addExact);
                leaveInPlace(request.target(), k, n);
            });
            if (!request.transferred().isEmpty()) anomaly(request.target(), "退回" + labels.source(),
                    reason + "，已退回 " + request.transferred());
            if (result.state() == TaskModuleState.FAILED) anomaly(request.target(), "退回" + labels.source(), result.message());
        });
        run(range, false, result -> {
            range.remaining().forEach((k, n) -> stranded.merge(k, n, Math::addExact));
            if (!range.remaining().isEmpty()) anomaly(anchor(), "背包余货", reason + "，未退回 " + range.remaining());
            stage = null;
        });
    }

    private void leaveInPlace(ContainerTarget target, String item, int count) {
        leftInPlace.computeIfAbsent(target.physicalPosition(), t -> new HashMap<>()).merge(item, count, Math::addExact);
    }

    private Map<String, Integer> cargoShells(Map<String, Integer> carried) {
        var shells = new LinkedHashMap<String, Integer>();
        carried.forEach((item, count) -> {
            if (!ItemIdentity.isEmptyBox(item)) return;
            var loans = collectedShells.get(item);
            int own = count - (loans == null ? 0 : loans.size());
            int wanted = Math.min(own, rangeRemaining.getOrDefault(item, 0));
            if (wanted > 0) shells.put(item, wanted);
        });
        return shells;
    }

    private void settleEmpty(Map<String, Integer> carried) {
        if (routing.range() != null) {
            var shells = cargoShells(carried);
            if (depositShells() && !shells.isEmpty()) {
                var bins = plan.destinations().stream().map(CacheLocations.Location::target)
                        .filter(bin -> !failedTargets.contains(bin.physicalPosition()))
                        .filter(bin -> shells.keySet().stream().anyMatch(item ->
                                remainderAvailability(bin, cargo.identity(item), Stage.RANGE, RegionStorageMode.NORMAL) != Status.FULL))
                        .toList();
                var transfer = depositRange(bins, shells, true);
                run(transfer, false, result -> {
                    if (!transfer.remaining().isEmpty()) {
                        var reason = requireEmptyContainers() ? "没有可用空箱" : "目的箱无可用空间或无法访问";
                        finish("空潜影盒未能存入，" + reason + " " + transfer.remaining(), Map.of(), true);
                    }
                });
            } else if (!rangeRemaining.isEmpty()) {
                finish("待存货物不足或未能存入 " + rangeRemaining, Map.of(), true);
            } else finish("存货结束", Map.of(), !stranded.isEmpty());
            return;
        }
        var policy = context.workspace().cleanupPolicy().emptyBoxWarehouse();
        boolean useWarehouse = policy != null && policy.enabled();
        var pack = context.inventory().backpackContents().orElseThrow();
        int freeSlots = pack.freeSlots();
        boolean pending = false;
        for (var source : cargo.sources.entrySet()) {
            if (yieldRequested && !carried.isEmpty()) break;
            var batch = new LinkedHashMap<String, Integer>();
            int slots = freeSlots;
            for (var entry : source.getValue().entrySet()) {
                if (entry.getValue() <= 0 || cargo.identity(entry.getKey()).kind() != EMPTY_BOX) continue;
                if (useWarehouse) {
                    int keep = Math.min(entry.getValue(), Math.max(0, policy.retainedLimit() - retainedEmpty));
                    retainedEmpty += keep;
                    if (keep > 0) leaveInPlace(source.getKey(), entry.getKey(), keep);
                    entry.setValue(entry.getValue() - keep);
                }
                if (entry.getValue() == 0) continue;
                pending = true;
                if (useWarehouse) {
                    int size = cargo.identity(entry.getKey()).stackLimit();
                    int slack = pack.remainingCapacity(entry.getKey(), size) - freeSlots * size;
                    int amount = Math.min(entry.getValue(), slack + slots * size);
                    if (amount > 0) {
                        batch.put(entry.getKey(), amount);
                        slots -= Math.ceilDiv(Math.max(0, amount - slack), size);
                    }
                } else if (carried.isEmpty() && freeSlots > 0) {
                    fetch(source.getKey(), Map.of(entry.getKey(), 1), WithdrawalPlacement.HOTBAR_FIRST);
                    return;
                }
            }
            if (!batch.isEmpty()) {
                fetch(source.getKey(), batch, WithdrawalPlacement.HOTBAR_FIRST);
                return;
            }
        }
        if (carried.isEmpty()) {
            finish(pending ? "背包没有可用空间取出剩余空盒" : labels.operation() + "结束", Map.of(), pending || !stranded.isEmpty());
            return;
        }
        key = carried.keySet().iterator().next();
        int held = carried.get(key);
        if (!useWarehouse) {
            route = cargo.route(key, 1);
            startRoute();
            return;
        }
        int keep = Math.min(held, Math.max(0, policy.retainedLimit() - retainedEmpty));
        if (keep > 0) {
            var range = moves.deposit(sources, Map.of(key, keep), (request, result) -> {
                int accepted = request.transferred().getOrDefault(key, 0);
                retainedEmpty += accepted;
                if (accepted > 0) leaveInPlace(request.target(), key, accepted);
                if (result.state() == TaskModuleState.FAILED) anomaly(request.target(), "保留空盒", result.message());
            });
            run(range, false, result -> {
                if (!range.remaining().isEmpty()) returnCargo(range.remaining(), labels.source() + "无法保留空盒");
            });
        } else {
            var bins = facility(ResourceReference.parse(policy.warehouseRef()));
            var range = depositRange(bins, carried, true);
            run(range, false, result -> {
                if (!range.remaining().isEmpty()) returnCargo(range.remaining(), "空盒仓库未能收下空盒");
            });
        }
    }

    private ContainerTarget anchor() {
        if (!sources.isEmpty()) return sources.getFirst();
        var p = client.player.blockPosition();
        return new ContainerTarget(new BlockPosition(p.getX(), p.getY(), p.getZ()), "container");
    }

    private void anomaly(ContainerTarget target, String stage, String reason) {
        anomalies++;
        context.workspace().recordAnomaly(target.position(), stage, reason);
    }

    private void stopWithCargo(String reason) {
        if (borrowedFrom != null && context.workspace().managedItems().getOrDefault(borrowedKey, 0) > 0) {
            var origin = borrowedFrom;
            deposit(List.of(origin), borrowedKey, 1, false, n -> {
                if (n == 1) clearBorrowedBox();
                finish(reason + (n == 1 ? "，借盒已归还 " : "，借盒未能归还 ") + origin.position(), Map.of(), true);
            });
        } else finish(reason, Map.of(), true);
    }

    TaskModuleResult finish(String reason, Map<String, Integer> unknown, boolean failed) {
        if (routing.range() != null) {
            rangeFull = unknown.isEmpty() && confirmedRangeFull();
            // A loan can itself be uncertain. Keep its physical key in the operation
            // result without adding the supplier's stock to the cargo receipt.
            unknown.forEach((item, count) -> {
                if (packedCredit.containsKey(item) || rangeRemaining.containsKey(item))
                    recordRange(item, count, null);
            });
        }
        var remaining = context.workspace().managedItems();
        String message = reason + "。" + labels.delivered() + " " + delivered + " 件，异常 " + anomalies + " 条";
        if (!returned.isEmpty()) message += "，已退回" + labels.source() + " " + returned;
        if (retainedEmpty > 0) message += "，按上限保留空盒 " + retainedEmpty + " 个";
        if (!sourceRemainders.isEmpty()) message += "，未处理来源物品 " + sourceRemainders;
        if (!unverifiedSources.isEmpty()) message += "，未核对来源箱 " + unverifiedSources;
        failed |= !sourceRemainders.isEmpty() || !unverifiedSources.isEmpty();
        if (!remaining.isEmpty()) {
            var slots = context.inventory().current().stream().flatMap(s -> s.slots().stream())
                    .filter(s -> s.count() > 0 && remaining.containsKey(s.key())
                            && !context.inventory().lockedSlots().contains(s.index()))
                    .map(s -> (s.index() + 1) + "格 " + s.key() + "×" + s.count()).toList();
            message += "，背包账面余货 " + remaining + "，对应栏位 " + slots;
        }
        if (!unknown.isEmpty()) message += "，待核实 " + unknown;
        return terminal = new TaskModuleResult(failed ? TaskModuleState.FAILED : TaskModuleState.SUCCEEDED, message, unknown);
    }

    public void requestStop() {
        stopping = true;
        if (active != null && taking) active.requestStop();
    }
    public void cancel() { requestStop(); }
    public boolean safeToStop() { return terminal != null; }
}
