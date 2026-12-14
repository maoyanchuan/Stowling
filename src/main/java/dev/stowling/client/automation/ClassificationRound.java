package dev.stowling.client.automation;

import dev.stowling.automation.*;
import dev.stowling.automation.ShulkerOperationsPort.PlacementConstraints;
import dev.stowling.backpack.BackpackModule;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.client.Minecraft;

import static dev.stowling.client.automation.ClassificationManifest.Kind.*;

/** The active batch owns only confirmed cargo. The finite source lists never include returned overflow. */
final class ClassificationRound implements TaskModuleExecutor {
    private enum Phase { LOADING, DELIVERING }
    private enum Stage { CATEGORY, LOCAL, ROBOT, OVERFLOW }
    private final Minecraft client;
    private final TaskExecutionContext context;
    private final IndependentClassification.Plan plan;
    private final ClassificationCargo cargo;
    private final ClassificationTransfers moves;
    private final MinecraftWarehouseManagement warehouses;
    private final WarehouseModule warehouse;
    private final ShulkerOperationsPort boxes;
    private final Function<ContainerTarget, PlacementConstraints> placement;
    private final TaskCleanupRouting routing;
    private final List<ContainerTarget> sources;
    private final Map<ResourceReference, List<ContainerTarget>> facilities = new LinkedHashMap<>();
    private final Set<BlockPosition> failedTargets = new HashSet<>();
    private final Map<BlockPosition, CacheSnapshot> observedBins = new HashMap<>();
    private final Set<BlockPosition> failedPlacementTargets = new HashSet<>();
    private final Map<String, Integer> returned = new LinkedHashMap<>();
    private final Map<ContainerTarget, Map<String, Integer>> leftInPlace = new HashMap<>();
    private final Map<BlockPosition, Map<String, Integer>> sourceRemainders = new LinkedHashMap<>();
    private final Set<BlockPosition> unverifiedSources;
    private final Set<ContainerTarget> failedBoxSources = new HashSet<>();
    private final Map<String, Integer> stranded = new LinkedHashMap<>();
    private final Map<String, Integer> packedCredit = new HashMap<>();
    // A later zone competes with the other deliveries of this batch, in configured order.
    private final Map<String, ClassificationCargo.Route> continuing = new HashMap<>();
    private TaskModuleExecutor active;
    private Consumer<TaskModuleResult> after;
    private TaskModuleResult terminal;
    private boolean yieldRequested, paused, worked;
    void requestYield() { yieldRequested = true; }
    boolean yielded() { return paused; }
    void resumeTurn() {
        paused = yieldRequested = worked = false;
        claimBatch = true;
        observedBins.clear();
        failedTargets.clear();
    }

    private Phase phase = Phase.LOADING;
    private boolean stopping, taking, claimBatch = true;
    private long delivered;
    private int anomalies;
    private int retainedEmpty;
    private String status = "准备背包分类批次";
    private String key;
    private ClassificationCargo.Route route;
    private Stage stage;
    private List<ContainerTarget> destinations = List.of();
    private int destination;
    private boolean reachable, accessFailed, unverifiedSpace;
    private boolean skippedPlacementForDelivery;
    private final Set<String> attemptedRefills = new HashSet<>();
    private final Map<BlockPosition, ContainerTarget> repairs = new LinkedHashMap<>();
    private final Set<BlockPosition> attemptedRepairs = new HashSet<>();
    private final Set<BlockPosition> unresolvedRepairs = new HashSet<>();
    private final Map<String, BlockPosition> waitingItems = new LinkedHashMap<>();
    private final Map<ContainerTarget, Map<String, Integer>> temporary = new LinkedHashMap<>();
    private final Set<ContainerTarget> surveyed = new HashSet<>();
    private ContainerTarget lastSource;
    private ContainerTarget borrowedFrom;
    private String borrowedKey;
    private boolean borrowedSourceShell;

    ClassificationRound(Minecraft client, TaskExecutionContext context, IndependentClassification.Plan plan,
            TaskCleanupRouting routing, MinecraftWarehouseManagement warehouses, MinecraftContainerModule containers,
            ShulkerOperationsPort boxes, Function<ContainerTarget, PlacementConstraints> placement, Set<BlockPosition> skipped) {
        this.client = client;
        this.context = context;
        this.plan = plan;
        this.routing = routing;
        this.warehouses = warehouses;
        this.boxes = boxes;
        this.placement = placement;
        unverifiedSources = new LinkedHashSet<>(skipped);
        anomalies = skipped.size();
        cargo = new ClassificationCargo(context, plan);
        cargo.observeBackpack(client, plan.backpack());
        sources = List.copyOf(cargo.sources.keySet());
        warehouse = context.storageAutomation().warehouseManagement(context);
        moves = new ClassificationTransfers(context, containers);
    }

    public TaskModuleResult start() { return tick(); }

    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (active != null) {
            var result = active.tick();
            if (ClassificationTransfers.pending(result)) return result;
            var completed = after;
            active = null;
            after = null;
            taking = false;
            if (!result.unconfirmed().isEmpty()) return finish(status + "，" + result.message(), result.unconfirmed(), true);
            completed.accept(result);
        } else if (stage != null) {
            deliver();
        } else {
            next();
        }
        if (paused) return TaskModuleResult.waiting("本批分类和收盒已完成，等待继续");
        return terminal == null ? TaskModuleResult.running(status) : terminal;
    }

    private void run(TaskModuleExecutor action, boolean acquisition, Consumer<TaskModuleResult> done) {
        worked = true;
        active = action;
        after = done;
        taking = acquisition;
    }

    private Map<String, Integer> backpack() {
        var contents = context.inventory().backpackContents().orElseThrow(() -> new IllegalStateException("等待完整背包栏位"));
        var available = new LinkedHashMap<>(contents.availableFrom(context.workspace().managedItems()));
        stranded.forEach((item, n) -> available.computeIfPresent(item, (k, count) -> Math.max(0, count - n)));
        available.values().removeIf(n -> n == 0);
        return available;
    }

    private void refresh(boolean claim) {
        var batch = claim ? ClassificationBatch.claim(context) : ClassificationBatch.inspect(context);
        cargo.observeBackpack(client, batch);
    }

    private void next() {
        refresh(!stopping && claimBatch);
        claimBatch = false;
        var carried = backpack();
        if (!repairs.isEmpty()) {
            if (stopping) {
                releaseTemporary(false);
                repairs.clear();
                waitingItems.clear();
                if (!carried.isEmpty()) returnCargo(carried, "停止分类，退回等待整理的货物");
                return;
            }
            var ready = new LinkedHashMap<>(carried);
            ready.keySet().removeAll(waitingItems.keySet());
            if (ready.keySet().stream().anyMatch(k -> cargo.identity(k).kind() != EMPTY_BOX)) {
                if (!prepareCarriedBoxes(ready, context.inventory().backpackContents().orElseThrow(), null)) {
                    beginDelivery(ready.keySet());
                }
                return;
            }
            repairOrRetry(carried);
            return;
        }
        boolean hasCargo = carried.keySet().stream().anyMatch(k -> cargo.identity(k).kind() != EMPTY_BOX);
        if (yieldRequested && !stopping && hasCargo) phase = Phase.DELIVERING;
        if (phase == Phase.DELIVERING && hasCargo) {
            if (!prepareCarriedBoxes(carried, context.inventory().backpackContents().orElseThrow(), null)) {
                beginDelivery(carried.keySet());
            }
            return;
        }
        if (!hasCargo) continuing.clear();
        if (stopping) {
            if (carried.isEmpty()) finish("分类已停止", Map.of(), !stranded.isEmpty());
            else returnCargo(carried, phase == Phase.LOADING ? "送货前停止" : "停止分类，退回空盒");
            return;
        }
        if (yieldRequested && worked && temporary.isEmpty() && waitingItems.isEmpty()) {
            if (!carried.isEmpty()) {
                settleEmpty(carried);
                return;
            }
            phase = Phase.LOADING;
            paused = true;
            return;
        }
        if (phase == Phase.DELIVERING) {
            phase = Phase.LOADING;
            claimBatch = true;
            return;
        }
        load(carried, hasCargo);
    }

    private void repairOrRetry(Map<String, Integer> carried) {
        var pack = context.inventory().backpackContents().orElseThrow();
        if (pack.cargoFreeSlots() == 0 && temporary.isEmpty()) {
            var hold = new LinkedHashMap<>(carried);
            hold.keySet().retainAll(waitingItems.keySet());
            if (!hold.isEmpty()) {
                status = "临时退回待分类区，为整理腾出背包空间";
                var range = moves.deposit(sources, hold, (request, result) -> {
                    if (!request.transferred().isEmpty()) {
                        temporary.put(request.target(), Map.copyOf(request.transferred()));
                    }
                });
                run(range, true, result -> {
                    if (!stopping && !range.remaining().isEmpty() && temporary.isEmpty()) {
                        if (pack.freeSlots() == 0) stopWithCargo("待分类区没有临时存放空间");
                        else startRepair();
                    }
                });
                return;
            }
        }
        startRepair();
    }

    private void startRepair() {
        var target = repairs.values().iterator().next();
        var carried = backpack();
        var material = waitingItems.entrySet().stream()
                .filter(e -> target.physicalPosition().equals(e.getValue()))
                .map(Map.Entry::getKey).filter(item -> cargo.identity(item).kind() == LOOSE)
                .max(Comparator.comparing(carried::containsKey))
                .orElse(null);
        if (material != null && temporary.isEmpty()
                && prepareRefill(target, material, carried.getOrDefault(material, 0))) return;
        restore(target, material, 0);
    }

    // Stage the missing loose stock while still at the bin. The last excess batch frees its slots.
    private boolean prepareRefill(ContainerTarget target, String item, int incoming) {
        var position = target.physicalPosition();
        var policy = target.storagePolicy();
        var snapshot = observedBins.get(position);
        if (snapshot == null || !policy.refillLoose() || failedPlacementTargets.contains(position)) return false;
        int limit = cargo.identity(item).stackLimit();
        var quota = WarehouseQuota.inspect(snapshot, policy, item, limit);
        int excess = quota.boxes() - quota.boxSlots();
        if (excess <= 0) return false;
        int missing = (quota.looseSlots() - quota.looseUsed()) * limit + quota.slack() - incoming;
        if (missing <= 0 || facility(routing.overflowDestination()).stream()
                .noneMatch(t -> !position.equals(t.physicalPosition()))) return false;
        var pack = context.inventory().backpackContents().orElseThrow();
        // Keep room for all excess boxes so the refill itself cannot force another trip.
        int reserve = Math.max(0, excess - pack.hotbarFreeSlots());
        int capacity = pack.cargoRemainingCapacity(item, limit) - reserve * limit;
        int count = Math.min(missing, capacity);
        if (count <= 0 || pack.freeSlots() < excess) return false;
        // Draining a shell would require a separate empty-box trip before quota delivery.
        var donor = ClassificationBin.inspect(snapshot, item).boxes().stream()
                .filter(box -> box.contents().size() == 1 && box.contents().getOrDefault(item, 0) > count)
                .filter(box -> StoragePackingPlanner.canUnpackBoxForRefill(policy, box.kind() == FULL_BOX))
                .min(Comparator.comparingInt(box -> box.contents().get(item))).orElse(null);
        if (donor == null || !attemptedRefills.add(target.position() + "/" + donor.key())) return false;
        borrow(target, donor.key(), () -> workBox(target, donor.key(), Map.of(item, count), true, work -> {
            var recovered = work.recovered().actualBoxItemKey();
            run(warehouse.returnBox(target, recovered), false, result -> {
                if (result.state() != TaskModuleState.SUCCEEDED) {
                    finish("补货后的潜影盒无法归还 " + target.position(), Map.of(), true);
                    return;
                }
                clearBorrowedBox();
                int moved = work.moved().getOrDefault(item, 0);
                if (context.inventory().observe().isEmpty() || backpack().getOrDefault(item, 0) < incoming + moved) {
                    stopWithCargo("拆盒后的散货数量未能确认，请核对背包");
                    return;
                }
                restore(target, item, moved);
            });
        }));
        return true;
    }

    private void restore(ContainerTarget target, String material, int local) {
        var position = target.physicalPosition();
        attemptedRepairs.add(position);
        var store = context.workspace().cleanupPolicy().emptyBoxWarehouse();
        var empty = store != null && store.enabled() ? facility(ResourceReference.parse(store.warehouseRef()))
                : List.<ContainerTarget>of();
        var overflow = facility(routing.overflowDestination());
        var expected = new LinkedHashMap<>(context.workspace().managedItems());
        var delivery = waitingDelivery(material, local, expected);
        status = "恢复分类箱预留格 " + target.position();
        var action = context.storageAutomation().restoreQuota(context, target, overflow, empty, delivery);
        run(action, local == 0, result -> {
            observedBins.remove(position);
            repairs.remove(position);
            if (local > 0 && !expected.equals(context.workspace().managedItems())) {
                stopWithCargo("原箱拆出的散货未能全部补回，请核对背包，" + result.message());
                return;
            }
            if (result.state() == TaskModuleState.SUCCEEDED) {
                warehouses.lastSlotRead(context, target).ifPresent(s -> observedBins.put(position, s));
            } else {
                unresolvedRepairs.add(position);
                anomaly(target, "恢复预留格", result.message());
                if (!expected.equals(context.workspace().managedItems())) {
                    releaseTemporary(false);
                    stopWithCargo("整理后背包仍有待核对物品，" + result.message());
                    return;
                }
            }
            if (repairs.isEmpty()) {
                releaseTemporary(!stopping);
                waitingItems.clear();
            }
        });
    }

    private StorageAutomationPort.QuotaDelivery waitingDelivery(String item, int local,
            Map<String, Integer> expected) {
        if (item == null) return null;
        int count = backpack().getOrDefault(item, 0);
        if (count == 0) return null;
        // Only incoming cargo earns delivery credit. Local stock must settle back into this bin.
        if (local > 0) expected.compute(item, (k, n) -> n == local ? null : n - local);
        return new StorageAutomationPort.QuotaDelivery(item, count, cargo.identity(item).stackLimit(), moved -> {
            int incoming = Math.max(0, moved - local);
            delivered += incoming;
            if (incoming > 0) expected.compute(item, (k, n) -> n == incoming ? null : n - incoming);
        });
    }

    private void releaseTemporary(boolean retry) {
        temporary.forEach((target, items) -> items.forEach((item, count) -> {
            if (retry && !unresolvedRepairs.contains(waitingItems.get(item))) {
                cargo.sources.computeIfAbsent(target, ignored -> new LinkedHashMap<>())
                        .merge(item, count, Math::addExact);
            } else {
                leaveInPlace(target, item, count);
                returned.merge(item, count, Math::addExact);
            }
        }));
        temporary.clear();
    }

    private void defer(ContainerTarget target, int count, int space) {
        var pos = target.physicalPosition();
        if (attemptedRepairs.contains(pos)) {
            unresolvedRepairs.add(pos);
            unverifiedSpace = true;
            return;
        }
        repairs.putIfAbsent(pos, target);
        waitingItems.put(key, pos);
        status = "等待恢复分类箱预留格 " + target.position();
        stage = null;
        if (space > 0) deposit(List.of(target), key, Math.min(space, count), true, ignored -> {});
    }

    private void load(Map<String, Integer> carried, boolean hasCargo) {
        var pack = context.inventory().backpackContents().orElseThrow();
        var pooled = plan.preprocessSourceBoxes() ? pooledMaterials(carried) : Map.<String, Long>of();
        String focus = packingFocus(pooled, carried, pack);
        if (focus != null) {
            int full = StoragePackingPlanner.BOX_SLOTS * cargo.identity(focus).stackLimit();
            if (surveyQuota(itemRoute(cargo.identity(focus)).targets())) return;
            if (carried.getOrDefault(focus, 0) >= full && prepack(focus, full)) return;
        }
        if (prepareCarriedBoxes(carried, pack, focus)) return;
        int focusSlots = 0;
        if (focus != null) {
            var entry = cargo.identity(focus);
            int size = entry.stackLimit();
            int full = StoragePackingPlanner.BOX_SLOTS * size;
            // Empty shells from earlier donors may now occupy the slots needed for the next donor.
            int missing = full - carried.getOrDefault(focus, 0) - stackSlack(pack, entry);
            if (missing > Math.max(0, pack.cargoFreeSlots() - operationSlots(pack)) * size) {
                var shells = new LinkedHashMap<>(carried);
                shells.keySet().removeIf(k -> cargo.identity(k).kind() != EMPTY_BOX);
                if (!shells.isEmpty()) {
                    stageEmptyShells(shells);
                    return;
                }
            }
            // Other cargo can use the slots left after reserving room for this full box.
            focusSlots = Math.max(0, Math.ceilDiv(missing, size));
        }

        boolean reserve = carried.keySet().stream().anyMatch(this::needsPackingSlot);
        boolean pending = false;
        for (var source : cargo.sources.entrySet()) {
            var request = new LinkedHashMap<String, Integer>();
            int slots = pack.cargoFreeSlots();
            boolean operationSlot = reserve;
            int reservedForFocus = focusSlots;
            for (var item : source.getValue().entrySet()) {
                var entry = cargo.identity(item.getKey());
                if (item.getValue() <= 0 || entry.kind() == EMPTY_BOX) continue;
                pending = true;
                if (entry.kind() == FULL_BOX && surveyQuota(itemRoute(entry).targets())) return;
                if (unpackLimit(entry, focus) > 0) {
                    boolean suppliesFocus = focus != null && entry.contents().containsKey(focus)
                            && carried.getOrDefault(focus, 0) < StoragePackingPlanner.BOX_SLOTS * cargo.identity(focus).stackLimit();
                    if (request.isEmpty() && (!hasCargo || suppliesFocus) && slots > operationSlots(pack)) {
                        fetch(source.getKey(), Map.of(entry.key(), 1), WithdrawalPlacement.CARGO);
                        return;
                    }
                    continue;
                }
                int size = entry.stackLimit();
                int slack = stackSlack(pack, entry);
                boolean keepSlot = operationSlots(pack) > 0 && (operationSlot || needsPackingSlot(entry.key()) || focus != null);
                int spare = slots - (keepSlot ? 1 : 0) - (entry.key().equals(focus) ? 0 : reservedForFocus);
                int amount = Math.min(item.getValue(), slack + Math.max(0, spare) * size);
                if (amount == 0 || keepSlot && slots == 0) continue;
                request.put(entry.key(), amount);
                int used = Math.ceilDiv(Math.max(0, amount - slack), size);
                slots -= used;
                if (entry.key().equals(focus)) reservedForFocus = Math.max(0, reservedForFocus - used);
                operationSlot = keepSlot;
            }
            if (!request.isEmpty()) {
                fetch(source.getKey(), request, WithdrawalPlacement.CARGO);
                return;
            }
        }
        if (hasCargo) beginDelivery(carried.keySet());
        else if (pending && !carried.isEmpty()) stageEmptyShells(carried);
        else if (pending) finish("背包没有足够的可用空间装货或操作潜影盒", Map.of(), true);
        else settleEmpty(carried);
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
        var targets = itemRoute(entry).targets();
        return targets.stream().anyMatch(t -> t.storagePolicy().mode() != StorageMode.NORMAL)
                || routing.overflowPackingEnabled() || !targets.isEmpty() && routing.robotWarehouse() != null;
    }

    private void stageEmptyShells(Map<String, Integer> shells) {
        var range = moves.deposit(List.copyOf(cargo.sources.keySet()), shells, (request, result) -> {
            status = "暂存本轮空盒 " + request.target().position();
            request.transferred().forEach((k, n) -> cargo.sources.get(request.target()).merge(k, n, Math::addExact));
            if (result.state() == TaskModuleState.FAILED) anomaly(request.target(), "暂存空盒", result.message());
        });
        run(range, true, result -> {
            if (range.confirmed().isEmpty() && !stopping) stopWithCargo("待分类区无法暂存空盒，背包空间不足");
        });
    }

    private void fetch(ContainerTarget target, Map<String, Integer> items, WithdrawalPlacement placement) {
        status = "取出 " + items + "，位置 " + target.position();
        var request = moves.withdrawal(target, items, placement);
        run(moves.visit(request), phase == Phase.LOADING, result -> {
            var received = request.transferred();
            var pending = cargo.sources.get(target);
            if (!received.isEmpty()) lastSource = target;
            var snapshot = request.hasFinalObservation() ? CacheSnapshot.from(request.contents()) : null;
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
        int excluded = leftInPlace.getOrDefault(target, Map.of()).getOrDefault(item, 0);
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

    private ClassificationCargo.Route itemRoute(ClassificationManifest.Entry entry) {
        var pending = continuing.get(entry.key());
        if (pending != null) return pending;
        // A mixed box is ready for delivery only after all claimed contents have been removed.
        if (entry.kind() == MIXED_BOX) return new ClassificationCargo.Route(plan.zones().size(), List.of(), null, null);
        if (entry.contents().size() == 1) {
            String material = entry.contents().keySet().iterator().next();
            return cargo.route(material, entry.contentLimits().get(material));
        }
        return cargo.route(entry.key(), entry.stackLimit());
    }

    private int unpackLimit(ClassificationManifest.Entry entry, String focus) {
        if (entry.kind() == MIXED_BOX) {
            return entry.contents().keySet().stream().anyMatch(item -> hasTarget(entry, item))
                    ? Integer.MAX_VALUE : 0;
        }
        if (entry.kind() != FULL_BOX && entry.kind() != PARTIAL_BOX) return 0;
        var targets = itemRoute(entry).targets();
        if (targets.isEmpty()) return 0;
        var mode = targets.getFirst().storagePolicy().mode();
        // Keep a pure half intact until the receiving bin is known, unless we need it for a source batch.
        if (mode == StorageMode.NORMAL || entry.kind() == PARTIAL_BOX && plan.preprocessSourceBoxes()
                && phase == Phase.LOADING && (mode == StorageMode.PER_ITEM_MIXED
                        || focus != null && entry.contents().containsKey(focus))) {
            return Integer.MAX_VALUE;
        }
        if (entry.kind() == FULL_BOX && mode == StorageMode.PER_ITEM_MIXED) {
            String material = entry.contents().keySet().iterator().next();
            return (int) Math.max(0, looseDeficit(targets, material, entry.contentLimits().get(material)) - pooledMaterials(backpack()).getOrDefault(material, 0L));
        }
        return 0;
    }

    private boolean hasTarget(ClassificationManifest.Entry box, String item) {
        return !cargo.route(item, box.contentLimits().get(item)).targets().isEmpty();
    }

    private boolean prepareCarriedBoxes(Map<String, Integer> carried, BackpackModule.Contents pack, String focus) {
        for (String item : carried.keySet()) {
            var entry = cargo.identity(item);
            if (entry.kind() == FULL_BOX && surveyQuota(itemRoute(entry).targets())) return true;
            int unpack = unpackLimit(entry, focus);
            if (unpack > 0) {
                unpack(entry, unpack, pack, focus);
                return true;
            }
        }
        return false;
    }

    private void unpack(ClassificationManifest.Entry entry, int maximum, BackpackModule.Contents pack, String focus) {
        var request = new LinkedHashMap<String, Integer>();
        // Placing a single box releases its slot. With no hotbar space that slot is needed for recovery.
        int free = pack.cargoFreeSlots();
        int reserve = operationSlots(pack);
        int slots = pack.boxes().stream().filter(b -> !b.locked() && b.key().equals(entry.key()))
                .mapToInt(b -> b.count() > 1 ? free - reserve
                        : free + (b.slot() >= 9 && reserve == 0 ? 1 : 0))
                .min().orElse(-1);
        var parts = new ArrayList<>(entry.contents().entrySet());
        parts.removeIf(part -> !hasTarget(entry, part.getKey()));
        if (focus != null) parts.sort(Comparator.comparing(part -> !part.getKey().equals(focus)));
        for (var part : parts) {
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
                    && unpackLimit(cargo.identity(k), focus) == 0).toList();
            if (!beginDelivery(ready)) returnCargo(Map.of(entry.key(), 1), "缺少拆盒和回收空间");
            return;
        }
        var site = itemRoute(entry).targets().stream().filter(t -> t.storagePolicy().mode() != StorageMode.NORMAL
                || request.keySet().stream().anyMatch(k -> !surfaceFull(observedBins.get(t.physicalPosition()), k)))
                .findFirst().orElseGet(() -> lastSource == null ? anchor() : lastSource);
        workBox(site, entry.key(), request, true, work -> {
            var pending = continuing.get(entry.key());
            if (pending != null) {
                work.moved().keySet().forEach(item -> continuing.putIfAbsent(item, pending));
                String remainder = work.recovered().actualBoxItemKey();
                if (!ItemIdentity.isEmptyBox(remainder)) continuing.putIfAbsent(remainder, pending);
            }
            if (work.moved().isEmpty() && !stopping) stopWithCargo("来源盒没有可确认取出的物品");
        });
    }

    private boolean beginDelivery(Collection<String> ready) {
        record Stop(ClassificationManifest.Entry entry, ClassificationCargo.Route route, double distance) {}
        var position = client.player == null ? null : client.player.position();
        var next = ready.stream().filter(k -> !waitingItems.containsKey(k)).map(cargo::identity).filter(entry -> entry.kind() != EMPTY_BOX).map(entry -> {
            var candidateRoute = itemRoute(entry);
            double distance = 0;
            if (position != null && !candidateRoute.targets().isEmpty()) {
                var target = candidateRoute.targets().getFirst().position();
                distance = position.distanceToSqr(target.x() + 0.5, target.y() + 0.5, target.z() + 0.5);
            }
            return new Stop(entry, candidateRoute, distance);
        }).min(Comparator.comparingInt((Stop stop) -> stop.route().zoneIndex())
                .thenComparing(stop -> stop.entry().kind()) // Loose, intact full boxes, then eligible partial boxes.
                .thenComparingDouble(Stop::distance).thenComparing(stop -> stop.entry().key())).orElse(null);
        if (next == null) return false;
        // The no-space fallback can encounter a carried full box before its loose quota was surveyed.
        if (next.entry().kind() == FULL_BOX && surveyQuota(next.route().targets())) return true;
        key = next.entry().key();
        route = next.route();
        skippedPlacementForDelivery = false;
        if (route.targets().isEmpty()) enter(Stage.OVERFLOW, facility(routing.overflowDestination()));
        else enter(Stage.CATEGORY, route.targets());
        return true;
    }

    private Map<String, Long> pooledMaterials(Map<String, Integer> carried) {
        var totals = new LinkedHashMap<String, Long>();
        var stores = new ArrayList<Map<String, Integer>>();
        stores.add(carried);
        stores.addAll(cargo.sources.values());
        for (var store : stores) {
            store.forEach((key, count) -> {
                var entry = cargo.identity(key);
                if (entry.kind() == LOOSE) totals.merge(key, (long) count, Long::sum);
                else if (donor(key)) entry.contents().forEach((k, n) -> totals.merge(k, (long) count * n, Long::sum));
            });
        }
        return totals;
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

    private boolean prepack(String item, int amount) {
        var target = lastSource == null ? anchor() : lastSource;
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
        for (var source : cargo.sources.entrySet()) {
            if (failedBoxSources.contains(source.getKey())) continue;
            for (var entry : source.getValue().entrySet()) {
                if (entry.getValue() > 0 && cargo.identity(entry.getKey()).kind() == EMPTY_BOX) {
                    fetch(source.getKey(), Map.of(entry.getKey(), 1), WithdrawalPlacement.HOTBAR_FIRST);
                    return true;
                }
            }
        }
        return false;
    }

    private boolean surveyQuota(List<ContainerTarget> targets) {
        var pending = targets.stream().filter(t -> t.storagePolicy().mode() == StorageMode.PER_ITEM_MIXED)
                .filter(t -> !surveyed.contains(t)).toList();
        if (pending.isEmpty()) return false;
        var scan = warehouse.stocktakeBestEffort(pending);
        run(scan, phase == Phase.LOADING, result -> {
            surveyed.addAll(pending);
            for (var failure : scan.failures()) {
                failedTargets.add(failure.target().physicalPosition());
                anomaly(failure.target(), "散货配额盘点", failure.reason());
            }
        });
        return true;
    }

    private int looseDeficit(List<ContainerTarget> targets, String item, int limit) {
        int quota = 0;
        long stored = 0;
        for (var target : targets) {
            if (target.storagePolicy().mode() != StorageMode.PER_ITEM_MIXED
                    || failedTargets.contains(target.physicalPosition())) continue;
            var stock = warehouses.lastSlotRead(context, target);
            if (stock.isEmpty()) return -1;
            quota = Math.max(quota, StoragePackingPlanner.looseLimit(target.storagePolicy(), stock.get().slots(), limit));
            stored += stock.get().counts().getOrDefault(item, 0);
        }
        return (int) Math.max(0, quota - stored);
    }

    private void enter(Stage next, List<ContainerTarget> targets) {
        phase = Phase.DELIVERING;
        stage = next;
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
        if (stage == Stage.CATEGORY && surveyQuota(destinations)) return;
        if (destination == destinations.size()) { advanceStage(count); return; }
        ContainerTarget target = destinations.get(destination++);
        if (failedTargets.contains(target.physicalPosition())) { accessFailed = true; return; }
        if (stage == Stage.CATEGORY && unresolvedRepairs.contains(target.physicalPosition())) {
            unverifiedSpace = true;
            return;
        }
        if (stage == Stage.CATEGORY && repairs.containsKey(target.physicalPosition())
                && cargo.identity(key).kind() == FULL_BOX) {
            defer(target, count, 0);
            return;
        }
        if (knownFull(target)) { reachable = true; return; }
        if (packsAt(target)) {
            readBin(target, count);
            return;
        }
        // A range receives only consecutive ordinary bins. A later policy cannot take their place.
        var ordinary = new ArrayList<ContainerTarget>();
        ordinary.add(target);
        while (destination < destinations.size()) {
            var candidate = destinations.get(destination);
            if (stage == Stage.CATEGORY && candidate.storagePolicy().mode() != StorageMode.NORMAL) break;
            destination++;
            if (failedTargets.contains(candidate.physicalPosition())) accessFailed = true;
            else if (knownFull(candidate)) reachable = true;
            else ordinary.add(candidate);
        }
        deposit(ordinary, key, count, true, ignored -> {});
    }

    private boolean packsAt(ContainerTarget target) {
        // Unclaimed cargo stays in its own box, even if overflow normally merges half boxes.
        if (stage == Stage.OVERFLOW && route.targets().isEmpty() && !cargo.identity(key).contents().isEmpty()) return false;
        return stage == Stage.CATEGORY && target.storagePolicy().mode() != StorageMode.NORMAL
                || stage == Stage.ROBOT || stage == Stage.OVERFLOW && routing.overflowPackingEnabled();
    }

    private StoragePolicy packingPolicy(ContainerTarget target) {
        return stage == Stage.CATEGORY ? target.storagePolicy() : new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null);
    }

    private static boolean surfaceFull(CacheSnapshot snapshot, String item) {
        if (snapshot == null || snapshot.slots() == 0 || snapshot.occupiedSlots() < snapshot.slots()) return false;
        return snapshot.stacks().stream().noneMatch(s -> s.getCount() < s.getMaxStackSize()
                && item.equals(MinecraftItemIdentity.key(s)));
    }

    private boolean knownFull(ContainerTarget target) {
        var snapshot = observedBins.get(target.physicalPosition());
        if (stage == Stage.CATEGORY && target.storagePolicy().ordered() && snapshot != null) {
            var incoming = cargo.identity(key);
            var quota = WarehouseQuota.inspect(snapshot, target.storagePolicy(), key, incoming.stackLimit());
            if (quota.needsRepair()) return false;
            if (incoming.kind() == FULL_BOX) return quota.boxSpace() == 0 && !canExchange(snapshot, incoming);
            if (incoming.kind() == PARTIAL_BOX && quota.boxSpace() == 0
                    && target.storagePolicy().partialBoxDestinationRef() == null) {
                String item = incoming.contents().keySet().iterator().next();
                if (plan.preprocessSourceBoxes() && WarehouseQuota.inspect(snapshot, target.storagePolicy(),
                        item, incoming.contentLimits().get(item)).looseSpace() > 0) return false;
                return matchingHalf(ClassificationBin.inspect(snapshot, item), incoming) == null;
            }
            if (incoming.kind() == LOOSE && quota.looseSpace() > 0) return false;
        }
        if (!packsAt(target)) return surfaceFull(snapshot, key);
        if (snapshot == null || snapshot.slots() == 0 || snapshot.occupiedSlots() < snapshot.slots()) return false;
        var entry = cargo.identity(key);
        var policy = packingPolicy(target);
        if (entry.kind() == FULL_BOX) return !canExchange(snapshot, entry);
        if (entry.kind() == EMPTY_BOX) return surfaceFull(snapshot, key);
        if (policy.partialBoxDestinationRef() != null) return false;
        var bin = ClassificationBin.inspect(snapshot, key);
        if (entry.kind() == PARTIAL_BOX) return surfaceFull(snapshot, key) && matchingHalf(bin, entry) == null;
        return bin.looseSpace(policy, entry.stackLimit()) == 0
                && bin.boxes().stream().noneMatch(box -> fits(box, entry.stackLimit()));
    }

    private void readBin(ContainerTarget target, int count) {
        status = "核对分类存放空间 " + target.position();
        var check = warehouse.stocktakeBestEffort(List.of(target));
        run(check, false, result -> {
            if (check.successfulCount() == 0) {
                accessFailed = true;
                failedTargets.add(target.physicalPosition());
                anomaly(target, "储存区盘点", check.failures().isEmpty() ? result.message() : check.failures().getFirst().reason());
                return;
            }
            var snapshot = warehouses.lastSlotRead(context, target).orElseThrow();
            observedBins.put(target.physicalPosition(), snapshot);
            planBin(target, snapshot, count);
        });
    }

    private void planBin(ContainerTarget target, CacheSnapshot snapshot, int count) {
        reachable = true;
        var entry = cargo.identity(key);
        var policy = packingPolicy(target);
        var quota = policy.ordered() ? WarehouseQuota.inspect(snapshot, policy, key, entry.stackLimit()) : null;
        if (quota != null && quota.needsRepair()) {
            defer(target, count, entry.kind() == LOOSE ? quota.looseSpace() : 0);
            return;
        }
        if (entry.kind() != LOOSE) {
            if (entry.kind() == FULL_BOX && stage == Stage.CATEGORY) {
                int free = quota == null ? snapshot.slots() - snapshot.occupiedSlots() : quota.boxSpace();
                if (free == 0) {
                    var half = exchangeCandidate(snapshot, entry);
                    if (half != null) exchange(target, entry, half);
                    return;
                }
                int amount = Math.min(free, count);
                deposit(List.of(target), key, amount, true, moved -> {
                    if (moved == amount && amount < count && canExchange(snapshot, entry)) destination--;
                });
                return;
            }
            if (entry.kind() == PARTIAL_BOX && !packedCredit.containsKey(key)) {
                mergeOrStoreHalf(target, entry);
            } else {
                var bins = entry.kind() == PARTIAL_BOX && policy.partialBoxDestinationRef() != null
                        ? partials(policy) : List.of(target);
                int allowed = quota == null || !bins.contains(target) ? count : Math.min(count, quota.boxSpace());
                if (allowed > 0) deposit(bins, key, allowed, true, ignored -> {});
            }
            return;
        }
        int size = entry.stackLimit();
        var bin = ClassificationBin.inspect(snapshot, key);
        int space = quota == null ? bin.looseSpace(policy, size) : quota.looseSpace();
        if (policy.mode() == StorageMode.PER_ITEM_MIXED) {
            int deficit = looseDeficit(destinations, key, size);
            if (deficit >= 0) space = Math.min(space, deficit);
        }
        int loose = Math.min(count, space);
        boolean sourceFull = quota == null && stage == Stage.CATEGORY && plan.preprocessSourceBoxes()
                && policy.mode() == StorageMode.MIXED && count >= StoragePackingPlanner.BOX_SLOTS * size;
        if (loose > 0 && !sourceFull) {
            deposit(List.of(target), key, loose, true, moved -> {
                if (moved == loose) {
                    var fresh = observedBins.get(target.physicalPosition());
                    var updated = quota != null && fresh != null ? ClassificationBin.inspect(fresh, key) : bin;
                    refillOrPack(target, updated, policy, count - moved);
                }
            });
        } else refillOrPack(target, bin, policy, count);
    }

    private boolean canExchange(CacheSnapshot snapshot, ClassificationManifest.Entry full) {
        return stage == Stage.CATEGORY && exchangeCandidate(snapshot, full) != null;
    }

    private ClassificationManifest.Entry exchangeCandidate(CacheSnapshot snapshot, ClassificationManifest.Entry full) {
        if (packedCredit.containsKey(full.key())) return null;
        String material = full.contents().keySet().iterator().next();
        return ClassificationBin.inspect(snapshot, material).boxes().stream()
                .filter(box -> box.kind() == PARTIAL_BOX && box.contents().containsKey(material))
                .min(Comparator.comparingInt(box -> box.contents().get(material))).orElse(null);
    }

    private void exchange(ContainerTarget target, ClassificationManifest.Entry full, ClassificationManifest.Entry half) {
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
                delivered += units(full.key()) - half.contents().values().iterator().next();
                continuing.put(half.key(), route);
                var updated = observedBins.get(target.physicalPosition());
                if (updated != null && canExchange(updated, full)) destination--;
            });
        });
    }

    private ClassificationManifest.Entry matchingHalf(ClassificationBin bin, ClassificationManifest.Entry incoming) {
        String material = incoming.contents().keySet().iterator().next();
        int fit = StoragePackingPlanner.BOX_SLOTS * incoming.contentLimits().get(material)
                - incoming.contents().get(material);
        // Prefer draining the carried box in one pass. Otherwise fill the fullest receiver first.
        return bin.boxes().stream().filter(box -> box.kind() == PARTIAL_BOX && box.contents().containsKey(material))
                .max(Comparator.comparing((ClassificationManifest.Entry box) -> box.contents().get(material) <= fit)
                        .thenComparingInt(box -> box.contents().get(material))).orElse(null);
    }

    private void mergeOrStoreHalf(ContainerTarget target, ClassificationManifest.Entry incoming) {
        var current = observedBins.get(target.physicalPosition());
        String item = incoming.contents().keySet().iterator().next();
        var binHere = ClassificationBin.inspect(current, item);
        if (!failedPlacementTargets.contains(target.physicalPosition())
                && matchingHalf(binHere, incoming) != null) {
            finishHalfSurvey(target, incoming, Map.of(target, target));
            return;
        }
        if (stage == Stage.CATEGORY && plan.preprocessSourceBoxes()
                && target.storagePolicy().mode() == StorageMode.MIXED
                && !failedPlacementTargets.contains(target.physicalPosition())) {
            int limit = incoming.contentLimits().get(item);
            var policy = target.storagePolicy();
            int space = policy.ordered() ? WarehouseQuota.inspect(current, policy, item, limit).looseSpace()
                    : binHere.looseSpace(policy, limit);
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
        var unread = owners.keySet().stream().filter(t -> !observedBins.containsKey(t.physicalPosition())).toList();
        if (unread.isEmpty()) {
            finishHalfSurvey(target, incoming, owners);
            return;
        }
        var scan = warehouse.stocktakeBestEffort(unread);
        run(scan, false, result -> {
            for (var failure : scan.failures()) anomaly(failure.target(), "查找同种半盒", failure.reason());
            for (var bin : unread) {
                if (scan.failures().stream().noneMatch(f -> f.target().equals(bin))) {
                    warehouses.lastSlotRead(context, bin).ifPresent(s -> observedBins.put(bin.physicalPosition(), s));
                }
            }
            finishHalfSurvey(target, incoming, owners);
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
            var snapshot = observedBins.get(origin.physicalPosition());
            if (snapshot == null) continue;
            var sourcePolicy = origin.storagePolicy();
            if (sourcePolicy.ordered() && WarehouseQuota.inspect(snapshot, sourcePolicy,
                    material, limit).needsRepair()) continue;
            var receiver = matchingHalf(ClassificationBin.inspect(snapshot, material), incoming);
            if (receiver == null) continue;
            if (capacity <= 0) {
                anomaly(origin, "分类合盒", "背包缺少拆装与回收空间，本次整盒存放");
                break;
            }
            int amount = fitting(receiver, material, limit, Math.min(capacity, incoming.contents().get(material)));
            if (amount == 0) continue;
            var owner = candidate.getValue();
            // A full box must go back to formal storage, even if its receiver came from outside.
            if (!owner.physicalPosition().equals(origin.physicalPosition())
                    && amount + receiver.contents().get(material) == StoragePackingPlanner.BOX_SLOTS * limit) {
                var formal = observedBins.get(owner.physicalPosition());
                if (formal == null || formal.occupiedSlots() == formal.slots()) continue;
                if (owner.storagePolicy().ordered() && WarehouseQuota.inspect(formal,
                        owner.storagePolicy(), material, limit).boxSpace() == 0) continue;
            }
            workBox(owner, incoming.key(), Map.of(material, amount), true, work -> {
                int moved = work.moved().getOrDefault(material, 0);
                if (moved == 0) { stopWithCargo("合盒未取出物品，已收回潜影盒"); return; }
                String remainder = work.recovered().actualBoxItemKey();
                if (stage == Stage.CATEGORY && !ItemIdentity.isEmptyBox(remainder)) continuing.put(remainder, route);
                key = material;
                fill(owner, origin, receiver, packingPolicy(owner), moved);
            });
            return;
        }
        var policy = packingPolicy(target);
        var bins = policy.partialBoxDestinationRef() == null ? List.of(target) : partials(policy);
        if (policy.ordered() && bins.contains(target)) {
            var snapshot = observedBins.get(target.physicalPosition());
            if (snapshot == null || WarehouseQuota.inspect(snapshot, policy, key, 1).boxSpace() == 0) return;
        }
        deposit(bins, key, 1, true, moved -> {
            if (moved > 0) stage = null; // A second identical incoming box can now fill this one.
        });
    }

    private void refillOrPack(ContainerTarget target, ClassificationBin bin, StoragePolicy policy,
            int remaining) {
        if (failedPlacementTargets.contains(target.physicalPosition())) {
            if (remaining > 0) skippedPlacementForDelivery = true;
            return;
        }
        int limit = cargo.identity(key).stackLimit();
        if (remaining == 0) {
            if (stopping || !policy.refillLoose()) return;
            // Re-read capacity after loose delivery before taking a donor out of this bin.
            var snapshot = warehouses.lastSlotRead(context, target);
            if (snapshot.isEmpty()) return;
            var current = ClassificationBin.inspect(snapshot.get(), key);
            for (var box : current.boxes()) {
                if (!box.contents().containsKey(key)) continue;
                int n = current.refill(policy, limit, box, policy.partialBoxDestinationRef() != null);
                var pack = context.inventory().backpackContents().orElseThrow();
                // Borrowing uses one slot. The recovered donor must still fit after taking loose stock.
                int space = pack.cargoRemainingCapacity(key, limit) - operationSlots(pack) * limit;
                n = Math.min(n, space);
                if (pack.freeSlots() > 0 && n > 0 && attemptedRefills.add(target.position() + "/" + box.key())) {
                    borrowAndRefill(target, box, n);
                    return;
                }
            }
            return;
        }
        int deficit = policy.mode() == StorageMode.PER_ITEM_MIXED ? looseDeficit(destinations, key, limit) : 0;
        if (deficit < 0) { unverifiedSpace = true; return; }
        int packable = StoragePackingPlanner.perItemPackingAmount(remaining, 0, deficit);
        if (packable == 0) return;
        var partial = bin.boxes().stream().filter(box -> fits(box, limit)).findFirst();
        if (partial.isPresent()) {
            fill(target, target, partial.get(), policy, packable);
            return;
        }
        if (policy.partialBoxDestinationRef() != null) {
            var outside = partials(policy);
            var scan = warehouse.stocktakeBestEffort(outside);
            run(scan, false, result -> {
                scan.failures().forEach(f -> anomaly(f.target(), "未满盒点", f.reason()));
                for (var source : outside) {
                    if (scan.failures().stream().anyMatch(f -> f.target().equals(source))) continue;
                    var snapshot = warehouses.lastSlotRead(context, source);
                    if (snapshot.isEmpty()) continue;
                    var donor = ClassificationBin.inspect(snapshot.get(), key).boxes().stream()
                            .filter(box -> fits(box, limit)).findFirst();
                    if (donor.isPresent()) { fill(target, source, donor.get(), policy, packable); return; }
                }
                newBox(target, policy, packable, bin);
            });
        } else newBox(target, policy, packable, bin);
    }

    private boolean fits(ClassificationManifest.Entry box, int limit) {
        if (stage == Stage.ROBOT && routing.mixedBoxes() || stage == Stage.OVERFLOW && routing.overflowPackingEnabled()) {
            return fitting(box, key, limit, Integer.MAX_VALUE) > 0;
        }
        return box.kind() == PARTIAL_BOX && box.contents().containsKey(key);
    }

    private static int fitting(ClassificationManifest.Entry box, String key, int size, int wanted) {
        var slots = new ArrayList<ShulkerTransferPlanner.Slot>();
        for (var part : box.contents().entrySet()) {
            int limit = box.contentLimits().get(part.getKey());
            for (int n = part.getValue(); n > 0; n -= limit) {
                slots.add(new ShulkerTransferPlanner.Slot(part.getKey(), Math.min(limit, n), limit));
            }
        }
        return RobotWarehousePackingPlan.fitting(slots, StoragePackingPlanner.BOX_SLOTS, Map.of(key, wanted),
                Map.of(key, size), true).getOrDefault(key, 0);
    }

    private void borrowAndRefill(ContainerTarget source, ClassificationManifest.Entry box, int count) {
        String material = key;
        borrow(source, box.key(), () -> workBox(source, box.key(), Map.of(material, count), true, work -> {
            String recovered = work.recovered().actualBoxItemKey();
            deposit(List.of(source), recovered, 1, false, returnedBox -> {
                if (returnedBox == 0) { stopWithCargo("补货后的潜影盒无法归还 " + source.position()); return; }
                clearBorrowedBox();
                int moved = work.moved().getOrDefault(material, 0);
                if (moved > 0) deposit(List.of(source), material, moved, false, accepted -> {
                    if (accepted < moved) stopWithCargo("拆盒补散货无法完成 " + source.position());
                });
            });
        }));
    }

    private void newBox(ContainerTarget target, StoragePolicy policy, int amount, ClassificationBin bin) {
        int size = cargo.identity(key).stackLimit();
        if (!StoragePackingPlanner.canPack(policy.allowPartialBoxes(), amount, 0, size)) return;
        if (policy.ordered() && bin.boxes().size() >= bin.slots()
                - StoragePackingPlanner.looseLimit(policy, bin.slots(), 1)
                && (policy.partialBoxDestinationRef() == null || amount >= StoragePackingPlanner.BOX_SLOTS * size)) return;
        if (bin.occupied() == bin.slots() && policy.partialBoxDestinationRef() == null) return;
        for (String held : backpack().keySet()) {
            if (cargo.identity(held).kind() == EMPTY_BOX) { fill(target, null, cargo.identity(held), policy, amount); return; }
        }
        for (var source : cargo.sources.entrySet()) {
            if (failedBoxSources.contains(source.getKey())) continue;
            for (var entry : source.getValue().entrySet()) {
                if (entry.getValue() > 0 && cargo.identity(entry.getKey()).kind() == EMPTY_BOX) {
                    var box = cargo.identity(entry.getKey());
                    fill(target, source.getKey(), box, policy, amount);
                    return;
                }
            }
        }
        var empty = context.workspace().cleanupPolicy().emptyBoxWarehouse();
        if (empty == null || !empty.enabled()) {
            unverifiedSpace = true;
            anomaly(target, "分类打包", "没有可用空潜影盒");
            return;
        }
        var supplies = facility(ResourceReference.parse(empty.warehouseRef()));
        var scan = warehouse.stocktakeBestEffort(supplies);
        run(scan, false, result -> {
            for (var failure : scan.failures()) anomaly(failure.target(), "空盒仓库", failure.reason());
            for (var supply : supplies) {
                if (scan.failures().stream().anyMatch(f -> f.target().equals(supply))) continue;
                var shell = warehouses.lastSlotRead(context, supply).stream()
                        .flatMap(s -> ClassificationManifest.from(s).stacks().stream()).filter(b -> b.kind() == EMPTY_BOX).findFirst();
                if (shell.isPresent()) { fill(target, supply, shell.get(), policy, amount); return; }
            }
            unverifiedSpace = true;
            anomaly(target, "分类打包", "空盒仓库没有可用空盒");
        });
    }

    private void fill(ContainerTarget target, ContainerTarget origin, ClassificationManifest.Entry box,
            StoragePolicy policy, int available) {
        int size = cargo.identity(key).stackLimit();
        int amount = fitting(box, key, size, available);
        if (amount == 0) return;
        if (policy.ordered() && origin != null && !origin.physicalPosition().equals(target.physicalPosition())
                && box.contents().getOrDefault(key, 0) + amount == StoragePackingPlanner.BOX_SLOTS * size) {
            var formal = observedBins.get(target.physicalPosition());
            if (formal == null || WarehouseQuota.inspect(formal, policy, key, size).boxSpace() == 0) return;
        }
        String material = key;
        Runnable pack = () -> workBox(target, box.key(), Map.of(material, amount), false, work -> {
            String packed = work.recovered().actualBoxItemKey();
            refresh(false);
            var result = cargo.identity(packed);
            var bins = result.kind() == PARTIAL_BOX && policy.partialBoxDestinationRef() != null
                    ? partials(policy) : List.of(target);
            deposit(bins, packed, 1, false, accepted -> {
                int moved = work.moved().getOrDefault(material, 0);
                clearBorrowedBox();
                if (accepted > 0) {
                    delivered += moved;
                    if (moved > 0 && moved < available) destination--;
                } else {
                    // Keep the physical box intact through the remaining destinations and tiers.
                    // Existing contents of a borrowed partial are not a new delivery.
                    packedCredit.put(packed, moved);
                    key = packed;
                    skippedPlacementForDelivery = false;
                }
            });
        });
        if (origin == null) pack.run(); else borrow(origin, box.key(), pack);
    }

    private void borrow(ContainerTarget source, String box, Runnable next) {
        if (context.inventory().backpackContents().orElseThrow().freeSlots() == 0) {
            unverifiedSpace = true;
            anomaly(source, "借盒", "背包没有借盒空间");
            return;
        }
        if (!boxOperationsAvailable(box)) return;
        var pending = cargo.sources.get(source);
        boolean sourceShell = pending != null && pending.getOrDefault(box, 0) > 0 && cargo.identity(box).kind() == EMPTY_BOX;
        status = "借出潜影盒 " + box + "，位置 " + source.position();
        var action = warehouse.withdrawBox(source, box);
        observedBins.remove(source.physicalPosition());
        run(action, phase == Phase.LOADING, result -> {
            if (result.state() == TaskModuleState.SUCCEEDED) {
                if (sourceShell) pending.put(box, pending.get(box) - 1);
                borrowedFrom = source;
                borrowedKey = box;
                borrowedSourceShell = sourceShell;
                next.run();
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
            } else { unverifiedSpace = true; anomaly(source, "借盒", result.message()); }
        });
    }

    private void workBox(ContainerTarget anchor, String box, Map<String, Integer> items, boolean withdraw,
            Consumer<ClassificationBoxWork> done) {
        if (!boxOperationsAvailable(box)) return;
        status = "拆装潜影盒 " + box + "，操作位置 " + anchor.position();
        var work = new ClassificationBoxWork(context, moves, boxes, placement.apply(anchor), box, items, withdraw);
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

    private void skipPlacement(ContainerTarget target, String reason) {
        failedPlacementTargets.add(target.physicalPosition());
        if (stage != null) skippedPlacementForDelivery = true;
        anomaly(target, "分类放盒", reason + "，本轮跳过此处放盒");
    }

    private void clearBorrowedBox() {
        borrowedFrom = null;
        borrowedKey = null;
        borrowedSourceShell = false;
    }

    private boolean boxOperationsAvailable(String box) {
        if (boxes != null) return true;
        stopWithCargo("分类任务缺少共用潜影盒操作，无法拆装 " + box);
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

    private List<ContainerTarget> facility(ResourceReference ref) {
        if (ref == null) return List.of();
        return facilities.computeIfAbsent(ref, id -> {
            var scan = CacheLocations.scan(context, id, TemporaryContainerResolver.TYPES, 1_000_000, true);
            if (!scan.succeeded()) {
                anomaly(anchor(), "目的地 " + id.encode(), scan.message());
                return List.of();
            }
            return scan.containers().stream().filter(t -> sources.stream()
                    .noneMatch(s -> s.physicalPosition().equals(t.physicalPosition()))).toList();
        });
    }

    private void advanceStage(int count) {
        if (stage == Stage.CATEGORY && route.next() != null) {
            if (cargo.identity(key).kind() == EMPTY_BOX) {
                route = route.next();
                enter(Stage.CATEGORY, route.targets());
            } else {
                continuing.put(key, route.next());
                stage = null;
            }
            return;
        }
        if ((stage == Stage.OVERFLOW || !skippedPlacementForDelivery) && (accessFailed && !reachable || unverifiedSpace)) {
            String reason = unverifiedSpace ? "目标仍有未能使用的容量" : "目的地无法访问";
            returnCargo(Map.of(key, count), reason);
        } else if (stage == Stage.CATEGORY && route.localOverflow() != null) {
            enter(Stage.LOCAL, facility(route.localOverflow()));
        } else if ((stage == Stage.CATEGORY || stage == Stage.LOCAL) && routing.robotWarehouse() != null) {
            enter(Stage.ROBOT, facility(routing.robotWarehouse()));
        } else if (stage != Stage.OVERFLOW) {
            enter(Stage.OVERFLOW, facility(routing.overflowDestination()));
        } else {
            returnCargo(Map.of(key, count), routing.overflowDestination() == null ? "未配置溢出目的地" : "溢出目的地没有可用空间");
        }
    }

    private void deposit(List<ContainerTarget> bins, String item, int count, boolean delivery, Consumer<Integer> done) {
        var range = depositRange(bins, Map.of(item, count), delivery);
        run(range, false, result -> done.accept(range.confirmed().getOrDefault(item, 0)));
    }

    private WarehouseDepositRange<MinecraftContainerModule.StorageRequest> depositRange(
            List<ContainerTarget> bins, Map<String, Integer> items, boolean delivery) {
        return moves.deposit(bins, items, (request, result) -> {
            status = "存入 " + items + "，位置 " + request.target().position();
            var position = request.target().physicalPosition();
            if (result.state() == TaskModuleState.SUCCEEDED && request.hasFinalObservation()) {
                observedBins.put(position, CacheSnapshot.from(request.contents()));
            } else observedBins.remove(position);
            if (delivery) request.transferred().forEach((item, n) -> {
                if (n > 0) delivered += units(item) * n;
            });
            if (result.state() == TaskModuleState.FAILED) {
                accessFailed = true;
                if (result.unconfirmed().isEmpty()) {
                    failedTargets.add(request.target().physicalPosition());
                    anomaly(request.target(), "分类存入", result.message());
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
                        anomaly(request.target(), "分类存入", "余量未存入，无法确认该箱已满");
                    }
                }
            }
        });
    }

    private long units(String item) {
        Integer credit = packedCredit.remove(item);
        if (credit != null) return credit;
        var entry = cargo.identity(item);
        return Math.max(1L, entry.contents().values().stream().mapToLong(Integer::longValue).sum());
    }

    private void returnCargo(Map<String, Integer> items, String reason) {
        stage = null;
        var range = moves.deposit(sources, items, (request, result) -> {
            status = "退回待分类区 " + request.target().position();
            request.transferred().forEach((k, n) -> {
                returned.merge(k, n, Math::addExact);
                leaveInPlace(request.target(), k, n);
            });
            if (!request.transferred().isEmpty()) anomaly(request.target(), "退回待分类区",
                    reason + "，已退回 " + request.transferred());
            if (result.state() == TaskModuleState.FAILED) anomaly(request.target(), "退回待分类区", result.message());
        });
        run(range, false, result -> {
            range.remaining().forEach((k, n) -> stranded.merge(k, n, Math::addExact));
            if (!range.remaining().isEmpty()) anomaly(anchor(), "背包余货", reason + "，未退回 " + range.remaining());
            stage = null;
        });
    }

    private void leaveInPlace(ContainerTarget target, String item, int count) {
        leftInPlace.computeIfAbsent(target, t -> new HashMap<>()).merge(item, count, Math::addExact);
    }

    private void settleEmpty(Map<String, Integer> carried) {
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
            finish(pending ? "背包没有可用空间取出剩余空盒" : "分类结束", Map.of(), pending || !stranded.isEmpty());
            return;
        }
        key = carried.keySet().iterator().next();
        skippedPlacementForDelivery = false;
        int held = carried.get(key);
        if (!useWarehouse) {
            route = cargo.route(key, 1);
            if (route.targets().isEmpty()) enter(Stage.OVERFLOW, facility(routing.overflowDestination()));
            else enter(Stage.CATEGORY, route.targets());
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
                if (!range.remaining().isEmpty()) returnCargo(range.remaining(), "待分类区无法保留空盒");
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
        if (!temporary.isEmpty()) releaseTemporary(false);
        var remaining = context.workspace().managedItems();
        String message = reason + "。已分 " + delivered + " 件，异常 " + anomalies + " 条";
        if (!returned.isEmpty()) message += "，已退回待分类区 " + returned;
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
