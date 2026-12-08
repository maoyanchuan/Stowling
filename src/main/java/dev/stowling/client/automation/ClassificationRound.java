package dev.stowling.client.automation;

import dev.stowling.automation.*;
import dev.stowling.automation.ShulkerOperationsPort.PlacementConstraints;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.client.Minecraft;

import static dev.stowling.client.automation.ClassificationManifest.Kind.*;

/** The active batch owns only confirmed cargo. The finite source lists never include returned overflow. */
final class ClassificationRound implements TaskModuleExecutor {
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
    private final Map<String, Integer> returned = new LinkedHashMap<>();
    private final Map<String, Integer> stranded = new LinkedHashMap<>();
    private final Map<String, Integer> packedCredit = new HashMap<>();
    private TaskModuleExecutor active;
    private Consumer<TaskModuleResult> after;
    private TaskModuleResult terminal;
    private boolean sending, stopping, taking, batchOpen;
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
    private final Set<String> attemptedRefills = new HashSet<>();
    private final Set<ContainerTarget> surveyed = new HashSet<>();
    private ContainerTarget lastSource;
    private ContainerTarget borrowedFrom;
    private String borrowedKey;

    ClassificationRound(Minecraft client, TaskExecutionContext context, IndependentClassification.Plan plan,
            TaskCleanupRouting routing, MinecraftWarehouseManagement warehouses, MinecraftContainerModule containers,
            ShulkerOperationsPort boxes, Function<ContainerTarget, PlacementConstraints> placement, int anomalies) {
        this.client = client;
        this.context = context;
        this.plan = plan;
        this.routing = routing;
        this.warehouses = warehouses;
        this.boxes = boxes;
        this.placement = placement;
        this.anomalies = anomalies;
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
        return terminal == null ? TaskModuleResult.running(status) : terminal;
    }

    private void run(TaskModuleExecutor action, boolean acquisition, Consumer<TaskModuleResult> done) {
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
        refresh(!stopping && !batchOpen);
        batchOpen = true;
        var carried = backpack();
        if (stopping && !sending) {
            if (carried.isEmpty()) finish("分类已停止", Map.of(), !stranded.isEmpty());
            else returnCargo(carried, "送货前停止");
            return;
        }
        String held = carried.keySet().stream().filter(k -> cargo.identity(k).kind() != EMPTY_BOX)
                .min(Comparator.comparingInt(k -> donor(k) && plan.preprocessSourceBoxes() ? 0 : 1)).orElse(null);
        if (held != null) {
            beginItem(held, carried.get(held));
            return;
        }
        if (stopping) {
            if (carried.isEmpty()) finish("本批送货结束，分类已停止", Map.of(), !stranded.isEmpty());
            else returnCargo(carried, "停止分类，退回空盒");
            return;
        }
        sending = false;
        for (var source : cargo.sources.entrySet()) {
            for (var item : source.getValue().entrySet()) {
                if (item.getValue() <= 0 || cargo.identity(item.getKey()).kind() == EMPTY_BOX) continue;
                if (!carried.isEmpty() && context.inventory().backpackContents().orElseThrow().freeSlots() < 2) {
                    stageEmptyShells(carried);
                    return;
                }
                batchOpen = false;
                fetch(source.getKey(), item.getKey(), item.getValue());
                return;
            }
        }
        settleEmpty(carried);
    }

    private void stageEmptyShells(Map<String, Integer> shells) {
        var range = moves.deposit(sources, shells, (request, result) -> {
            status = "暂存本轮空盒 " + request.target().position();
            request.transferred().forEach((k, n) -> cargo.sources.get(request.target()).merge(k, n, Math::addExact));
            if (result.state() == TaskModuleState.FAILED) anomaly(request.target(), "暂存空盒", result.message());
        });
        run(range, true, result -> {
            if (range.confirmed().isEmpty() && !stopping) stopWithCargo("待分类区无法暂存空盒，背包空间不足");
        });
    }

    private void fetch(ContainerTarget target, String item, int wanted) {
        var entry = cargo.identity(item);
        var pack = context.inventory().backpackContents().orElseThrow();
        int amount = Math.min(entry.kind() == LOOSE ? wanted : 1, pack.remainingCapacity(item, entry.stackLimit()));
        if (amount == 0) {
            finish("背包没有可用空间，待分类物品仍在 " + target.position(), Map.of(), true);
            return;
        }
        withdraw(target, item, amount, (result, moved) -> {
            if (moved > 0) lastSource = target;
            var pending = cargo.sources.get(target);
            int left = pending.getOrDefault(item, 0) - moved;
            if (moved < amount && !stopping) {
                anomaly(target, "来源取货", item + " 实收 " + moved + "/" + amount + "，" + result.message());
                left = 0;
            }
            pending.put(item, Math.max(0, left));
        });
    }

    private void withdraw(ContainerTarget target, String item, int count, BiConsumer<TaskModuleResult, Integer> done) {
        status = "取出 " + item + "，位置 " + target.position();
        var request = moves.withdrawal(target, Map.of(item, count));
        var visit = moves.visit(request);
        run(visit, !sending, result -> {
            done.accept(result, request.transferred().getOrDefault(item, 0));
        });
    }

    private boolean donor(String item) {
        var kind = cargo.identity(item).kind();
        return kind == PARTIAL_BOX || kind == MIXED_BOX;
    }

    private void beginItem(String item, int held) {
        var entry = cargo.identity(item);
        String material = item;
        int limit = entry.stackLimit();
        if (entry.kind() != LOOSE && entry.kind() != EMPTY_BOX && entry.contents().size() == 1) {
            material = entry.contents().keySet().iterator().next();
            limit = entry.contentLimits().get(material);
        }
        route = cargo.route(material, limit);
        var first = route.targets().isEmpty() ? null : route.targets().getFirst();
        var mode = first == null ? StorageMode.NORMAL : first.storagePolicy().mode();
        int neededLoose = 0;
        if (entry.kind() == FULL_BOX && mode == StorageMode.PER_ITEM_MIXED) {
            if (surveyQuota(route.targets())) return;
            neededLoose = (int) Math.max(0, looseDeficit(route.targets(), material, limit) - pooledLoose(material));
        }
        boolean unpack = entry.kind() == MIXED_BOX
                || (entry.kind() == FULL_BOX || entry.kind() == PARTIAL_BOX)
                && (mode == StorageMode.NORMAL || neededLoose > 0
                        || entry.kind() == PARTIAL_BOX && plan.preprocessSourceBoxes());
        if (unpack) {
            var anchor = first == null ? anchor() : first;
            var pack = context.inventory().backpackContents().orElseThrow();
            var request = new LinkedHashMap<String, Integer>();
            int slots = pack.freeSlots();
            for (var part : entry.contents().entrySet()) {
                int size = entry.contentLimits().get(part.getKey());
                int slack = pack.remainingCapacity(part.getKey(), size) - pack.freeSlots() * size;
                int count = Math.min(part.getValue(), slack + slots * size);
                if (neededLoose > 0) count = Math.min(count, neededLoose);
                if (count > 0) {
                    request.put(part.getKey(), count);
                    slots -= Math.ceilDiv(Math.max(0, count - slack), size);
                }
            }
            if (request.isEmpty()) {
                var loose = backpack().keySet().stream().filter(k -> cargo.identity(k).kind() == LOOSE).findFirst();
                if (loose.isPresent()) beginItem(loose.get(), backpack().get(loose.get()));
                else returnCargo(Map.of(item, 1), "缺少拆盒和回收空间");
                return;
            }
            workBox(anchor, item, request, true, work -> {
                if (work.moved().isEmpty() && !stopping) stopWithCargo("来源盒没有可确认取出的物品");
            });
            return;
        }
        boolean preprocessLoose = !stopping && plan.preprocessSourceBoxes() && entry.kind() == LOOSE
                && mode != StorageMode.NORMAL && (!sending || mode == StorageMode.PER_ITEM_MIXED);
        if (preprocessLoose && mode == StorageMode.PER_ITEM_MIXED) {
            if (surveyQuota(route.targets())) return;
            preprocessLoose = looseDeficit(route.targets(), item, limit) == 0;
        }
        if (preprocessLoose && held < StoragePackingPlanner.BOX_SLOTS * limit) {
            int capacity = context.inventory().backpackContents().orElseThrow().remainingCapacity(item, limit);
            for (var source : cargo.sources.entrySet()) {
                int count = source.getValue().getOrDefault(item, 0);
                if (count > 0 && capacity > limit) {
                    fetch(source.getKey(), item, Math.min(count, Math.min(capacity - limit,
                            StoragePackingPlanner.BOX_SLOTS * limit - held)));
                    return;
                }
            }
            if (context.inventory().backpackContents().orElseThrow().freeSlots() > 1) {
                for (var source : cargo.sources.entrySet()) {
                    for (var part : source.getValue().entrySet()) {
                        var box = cargo.identity(part.getKey());
                        if (part.getValue() > 0 && donor(box.key()) && box.contents().containsKey(item)) {
                            fetch(source.getKey(), box.key(), 1);
                            return;
                        }
                    }
                }
            }
        }
        if (preprocessLoose && held >= StoragePackingPlanner.BOX_SLOTS * limit
                && prepack(item, StoragePackingPlanner.BOX_SLOTS * limit)) return;
        key = item;
        if (route.targets().isEmpty()) enter(Stage.OVERFLOW, facility(routing.overflowDestination()));
        else enter(Stage.CATEGORY, route.targets());
    }

    private long pooledLoose(String item) {
        long total = 0;
        var stores = new ArrayList<>(cargo.sources.values());
        stores.add(backpack());
        for (var store : stores) {
            total += store.getOrDefault(item, 0);
            for (var stock : store.entrySet()) {
                if (donor(stock.getKey())) total += (long) stock.getValue()
                        * cargo.identity(stock.getKey()).contents().getOrDefault(item, 0);
            }
        }
        return total;
    }

    private boolean prepack(String item, int amount) {
        String shell = backpack().keySet().stream().filter(k -> cargo.identity(k).kind() == EMPTY_BOX)
                .findFirst().orElse(null);
        if (shell != null) {
            workBox(lastSource == null ? anchor() : lastSource, shell, Map.of(item, amount), false, work -> {
                if (!stopping && work.moved().getOrDefault(item, 0) != amount) {
                    stopWithCargo("来源装盒未达到计划数量，已收回潜影盒");
                }
            });
            return true;
        }
        if (context.inventory().backpackContents().orElseThrow().freeSlots() == 0) return false;
        for (var source : cargo.sources.entrySet()) {
            for (var entry : source.getValue().entrySet()) {
                if (entry.getValue() > 0 && cargo.identity(entry.getKey()).kind() == EMPTY_BOX) {
                    fetch(source.getKey(), entry.getKey(), 1);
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
        run(scan, !sending, result -> {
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
        if (stopping && !sending) { stage = null; return; }
        if (stage == Stage.CATEGORY && surveyQuota(destinations)) return;
        if (destination == destinations.size()) { advanceStage(count); return; }
        ContainerTarget target = destinations.get(destination++);
        if (failedTargets.contains(target.physicalPosition())) { accessFailed = true; return; }
        if (stage == Stage.CATEGORY && target.storagePolicy().mode() != StorageMode.NORMAL
                || stage == Stage.ROBOT || stage == Stage.OVERFLOW && routing.overflowPackingEnabled()) {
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
            else ordinary.add(candidate);
        }
        sending = true;
        deposit(ordinary, key, count, true, ignored -> {});
    }

    private void readBin(ContainerTarget target, int count) {
        var check = warehouse.stocktakeBestEffort(List.of(target));
        run(check, false, result -> {
            if (check.successfulCount() == 0) {
                accessFailed = true;
                failedTargets.add(target.physicalPosition());
                anomaly(target, "储存区盘点", check.failures().isEmpty() ? result.message() : check.failures().getFirst().reason());
                return;
            }
            if (stopping && !sending) { stage = null; return; }
            var snapshot = warehouses.lastSlotRead(context, target).orElseThrow();
            planBin(target, snapshot, count);
        });
    }

    private void planBin(ContainerTarget target, CacheSnapshot snapshot, int count) {
        reachable = true;
        var entry = cargo.identity(key);
        var policy = stage == Stage.CATEGORY ? target.storagePolicy()
                : new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null);
        if (entry.kind() != LOOSE) {
            if (entry.kind() == PARTIAL_BOX && policy.partialBoxDestinationRef() != null) {
                deposit(partials(policy), key, count, true, ignored -> {});
            } else deposit(List.of(target), key, count, true, ignored -> {});
            sending = true;
            return;
        }
        int size = entry.stackLimit();
        var bin = ClassificationBin.inspect(snapshot, key);
        int space = bin.looseSpace(policy, size);
        if (policy.mode() == StorageMode.PER_ITEM_MIXED) {
            int deficit = looseDeficit(destinations, key, size);
            if (deficit >= 0) space = Math.min(space, deficit);
        }
        int loose = Math.min(count, space);
        boolean sourceFull = stage == Stage.CATEGORY && plan.preprocessSourceBoxes()
                && policy.mode() == StorageMode.MIXED && count >= StoragePackingPlanner.BOX_SLOTS * size;
        if (loose > 0 && !sourceFull) {
            sending = true;
            deposit(List.of(target), key, loose, true, moved -> {
                if (moved != loose) return;
                if (!stopping && plan.preprocessSourceBoxes() && policy.mode() == StorageMode.PER_ITEM_MIXED
                        && count > moved && looseDeficit(destinations, key, size) == 0) {
                    stage = null; // Plan source packing again with only the surplus.
                } else refillOrPack(target, bin, policy, count - moved);
            });
        } else refillOrPack(target, bin, policy, count);
    }

    private void refillOrPack(ContainerTarget target, ClassificationBin bin, StoragePolicy policy,
            int remaining) {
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
                if (n > 0 && attemptedRefills.add(target.position() + "/" + box.key())) {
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
                borrowedFrom = null;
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
        if (bin.occupied() == bin.slots() && policy.partialBoxDestinationRef() == null) return;
        for (String held : backpack().keySet()) {
            if (cargo.identity(held).kind() == EMPTY_BOX) { fill(target, null, cargo.identity(held), policy, amount); return; }
        }
        for (var source : cargo.sources.entrySet()) {
            for (var entry : source.getValue().entrySet()) {
                if (entry.getValue() > 0 && cargo.identity(entry.getKey()).kind() == EMPTY_BOX) {
                    var box = cargo.identity(entry.getKey());
                    source.getValue().put(box.key(), entry.getValue() - 1);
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
        int amount = fitting(box, key, cargo.identity(key).stackLimit(), available);
        if (amount == 0) return;
        String material = key;
        Runnable pack = () -> workBox(target, box.key(), Map.of(material, amount), false, work -> {
            String packed = work.recovered().actualBoxItemKey();
            refresh(false);
            var result = cargo.identity(packed);
            var bins = result.kind() == PARTIAL_BOX && policy.partialBoxDestinationRef() != null
                    ? partials(policy) : List.of(target);
            deposit(bins, packed, 1, false, accepted -> {
                int moved = work.moved().getOrDefault(material, 0);
                if (accepted > 0) {
                    borrowedFrom = null;
                    delivered += moved;
                    if (moved > 0 && moved < available) destination--;
                } else {
                    // Keep the physical box intact through the remaining destinations and tiers.
                    // Existing contents of a borrowed partial are not a new delivery.
                    packedCredit.put(packed, moved);
                    borrowedFrom = null;
                    key = packed;
                }
            });
        });
        sending = true;
        if (origin == null) pack.run(); else borrow(origin, box.key(), pack);
    }

    private void borrow(ContainerTarget source, String box, Runnable next) {
        if (!boxOperationsAvailable(box)) return;
        status = "借出潜影盒 " + box + "，位置 " + source.position();
        var action = warehouse.withdrawBox(source, box);
        run(action, !sending, result -> {
            if (result.state() == TaskModuleState.SUCCEEDED) {
                borrowedFrom = source;
                borrowedKey = box;
                next.run();
            }
            else { unverifiedSpace = true; anomaly(source, "借盒", result.message()); }
        });
    }

    private void workBox(ContainerTarget anchor, String box, Map<String, Integer> items, boolean withdraw,
            Consumer<ClassificationBoxWork> done) {
        if (!boxOperationsAvailable(box)) return;
        status = "拆装潜影盒 " + box + "，操作位置 " + anchor.position();
        var work = new ClassificationBoxWork(context, moves, boxes, placement.apply(anchor), box, items, withdraw);
        run(work, withdraw && !sending, result -> {
            if (work.recovered() != null && borrowedFrom != null) borrowedKey = work.recovered().actualBoxItemKey();
            if (work.recovered() != null && result.state() == TaskModuleState.SUCCEEDED) done.accept(work);
            else if (stopping && work.recovered() == null && result.state() == TaskModuleState.SUCCEEDED) stage = null;
            else stopWithCargo(result.message());
        });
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
        if (stopping || accessFailed && !reachable || unverifiedSpace) {
            String reason = stopping ? "分类停止，当前目的地未收下"
                    : unverifiedSpace ? "目标仍有未能使用的容量" : "目的地无法访问";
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
        var range = moves.deposit(bins, Map.of(item, count), (request, result) -> {
            status = "存入 " + item + "，位置 " + request.target().position();
            int n = request.transferred().getOrDefault(item, 0);
            if (delivery && n > 0) delivered += units(item) * n;
            if (result.state() == TaskModuleState.FAILED) {
                accessFailed = true;
                if (result.unconfirmed().isEmpty()) {
                    failedTargets.add(request.target().physicalPosition());
                    anomaly(request.target(), "分类存入", result.message());
                }
            } else {
                reachable = true;
                if (delivery && request.remaining().getOrDefault(item, 0) > 0) {
                    boolean stillFits = !request.hasFinalObservation() || request.contents().stream()
                            .anyMatch(stack -> stack.isEmpty() || MinecraftItemIdentity.key(stack).equals(item)
                                    && stack.getCount() < stack.getMaxStackSize());
                    if (stillFits) {
                        unverifiedSpace = true;
                        anomaly(request.target(), "分类存入", "余量未存入，无法确认该箱已满");
                    }
                }
            }
        });
        run(range, false, result -> done.accept(range.confirmed().getOrDefault(item, 0)));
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
            request.transferred().forEach((k, n) -> returned.merge(k, n, Math::addExact));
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

    private void settleEmpty(Map<String, Integer> carried) {
        var policy = context.workspace().cleanupPolicy().emptyBoxWarehouse();
        for (var source : cargo.sources.entrySet()) {
            for (var entry : source.getValue().entrySet()) {
                if (entry.getValue() <= 0) continue;
                if (policy != null && policy.enabled()) {
                    int keep = Math.min(entry.getValue(), Math.max(0, policy.retainedLimit() - retainedEmpty));
                    retainedEmpty += keep;
                    entry.setValue(entry.getValue() - keep);
                }
                if (entry.getValue() > 0 && carried.isEmpty()) {
                    fetch(source.getKey(), entry.getKey(), entry.getValue());
                    return;
                }
            }
        }
        if (carried.isEmpty()) { finish("分类结束", Map.of(), !stranded.isEmpty()); return; }
        key = carried.keySet().iterator().next();
        int held = carried.get(key);
        if (policy == null || !policy.enabled()) {
            route = cargo.route(key, 1);
            if (route.targets().isEmpty()) enter(Stage.OVERFLOW, facility(routing.overflowDestination()));
            else enter(Stage.CATEGORY, route.targets());
            return;
        }
        int keep = Math.min(held, Math.max(0, policy.retainedLimit() - retainedEmpty));
        if (keep > 0) {
            deposit(sources, key, keep, false, accepted -> {
                retainedEmpty += accepted;
                if (accepted < keep) returnCargo(Map.of(key, keep - accepted), "待分类区无法保留空盒");
            });
        } else {
            var bins = facility(ResourceReference.parse(policy.warehouseRef()));
            deposit(bins, key, held, true, accepted -> {
                if (accepted < held) returnCargo(Map.of(key, held - accepted), "空盒仓库未能收下空盒");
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
            borrowedFrom = null;
            deposit(List.of(origin), borrowedKey, 1, false, n -> finish(reason
                    + (n == 1 ? "，借盒已归还 " : "，借盒未能归还 ") + origin.position(), Map.of(), true));
        } else finish(reason, Map.of(), true);
    }

    TaskModuleResult finish(String reason, Map<String, Integer> unknown, boolean failed) {
        var remaining = context.workspace().managedItems();
        String message = reason + "。已分 " + delivered + " 件，异常 " + anomalies + " 条";
        if (!returned.isEmpty()) message += "，已退回待分类区 " + returned;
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
