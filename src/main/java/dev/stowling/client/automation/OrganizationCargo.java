package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.WarehouseDepositRange;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import dev.stowling.v2.runtime.modules.WarehouseVisit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.world.item.ItemStack;

/** Tracks only confirmed pickups from this organization round, grouped by destination. */
final class OrganizationCargo {
    private static final class Load {
        final Map<String, Integer> items = new LinkedHashMap<>();
        final LinkedHashMap<ContainerTarget, Map<String, Integer>> sources = new LinkedHashMap<>();
        boolean hasLoose;

        void add(ContainerTarget source, Map<String, Integer> pickup) {
            var origin = sources.computeIfAbsent(source, ignored -> new LinkedHashMap<>());
            pickup.forEach((key, count) -> {
                origin.merge(key, count, Math::addExact);
                items.merge(key, count, Math::addExact);
            });
        }
    }

    private record Return(ContainerTarget source, Map<String, Integer> items) {}
    private final TaskExecutionContext context;
    private final MinecraftContainerModule.Storage storage;
    private final OrganizationModule.Rearrange rearrange;
    private final Set<BlockPosition> fullBoxes;
    private final List<ContainerTarget> empties;
    private final List<ContainerTarget> overflow;
    private final Load boxes = new Load();
    private final Load goods = new Load();
    private final ArrayDeque<Return> returns = new ArrayDeque<>();
    private final List<String> issues = new ArrayList<>();
    private final Function<Map<String, Integer>, WarehouseModule.RangeTransfer> depositOverflow;
    private WarehouseModule.RangeTransfer range;
    private Map<String, Integer> managedBeforePacking;
    private WarehouseDepositRange<MinecraftContainerModule.StorageRequest> delivery;
    private WarehouseVisit sorting;
    private List<ItemStack> observed;

    OrganizationCargo(TaskExecutionContext context, MinecraftContainerModule.Storage storage,
            OrganizationModule.Rearrange rearrange, Set<BlockPosition> fullBoxes,
            List<ContainerTarget> empties, List<ContainerTarget> overflow,
            Function<Map<String, Integer>, WarehouseModule.RangeTransfer> depositOverflow) {
        this.context = context;
        this.storage = storage;
        this.rearrange = rearrange;
        this.fullBoxes = fullBoxes;
        this.empties = empties;
        this.overflow = overflow;
        this.depositOverflow = depositOverflow;
    }

    void collect(OrganizationTransaction.Trip trip, OrganizationTransaction transaction) {
        if (transaction.emptyShell() != null) {
            // A shell created by unpacking no longer has a reserved slot in the source.
            boxes.items.merge(transaction.emptyShell(), 1, Math::addExact);
        }
        if (!transaction.pickup().isEmpty()) {
            var load = trip.job().overflow() ? goods : boxes;
            load.hasLoose |= trip.job().kind() == OrganizationPlan.Kind.OVERFLOW_LOOSE;
            load.add(trip.source(), transaction.pickup());
        }
    }

    boolean isEmpty() {
        return boxes.items.isEmpty() && goods.items.isEmpty() && returns.isEmpty();
    }

    TaskModuleResult flush() {
        if (sorting != null) return finishReturn();
        var restore = returns.peekFirst();
        var load = boxes.items.isEmpty() ? goods : boxes;
        if (restore == null && load == goods && depositOverflow != null) return flushOverflow();
        if (delivery == null) {
            var items = restore == null ? load.items : restore.items();
            if (!canDeliver(items)) {
                return TaskModuleResult.failed("待送物品已变化或被锁定，请核对背包");
            }
            var targets = restore != null ? List.of(restore.source()) : destinations(load);
            delivery = OrganizationTransaction.deliver(context, storage, targets, fullBoxes, items);
        }
        var result = delivery.tick();
        if (pending(result) || !result.unconfirmed().isEmpty()) return result;
        var left = delivery.remaining();
        delivery = null;
        if (restore != null) {
            if (!left.isEmpty()) {
                return TaskModuleResult.failed("余货未能全部归还至 " + restore.source().position()
                        + "，请核对背包 " + left);
            }
            observed = null;
            var source = restore.source();
            sorting = new WarehouseVisit(context.navigation(), source,
                    () -> rearrange.open(source, slots -> {
                        observed = slots;
                        return OrganizationLayout.next(slots, source.storagePolicy());
                    }));
            return TaskModuleResult.running("已归还余货，正在整理原箱");
        }
        return settle(load, left);
    }

    private TaskModuleResult flushOverflow() {
        TaskModuleResult result;
        if (range == null) {
            if (!canDeliver(goods.items)) return TaskModuleResult.failed("待送物品已变化或被锁定，请核对背包");
            managedBeforePacking = context.workspace().managedItems();
            range = depositOverflow.apply(goods.items);
            result = range.start();
        } else result = range.tick();
        if (pending(result) || !result.unconfirmed().isEmpty()) return result;
        var receipt = range.quantities();
        if (!receipt.unconfirmed().isEmpty()) {
            return TaskModuleResult.unconfirmed(result.message(), receipt.unconfirmed());
        }
        if (result.state() == TaskModuleState.FAILED) issues.add(range.failureReason().orElse(result.message()));
        // A pooled loan can outlast a mixed packing batch. Return only new managed shells.
        context.workspace().managedItems().forEach((item, count) -> {
            if (!ItemIdentity.isEmptyBox(item)) return;
            int added = count - managedBeforePacking.getOrDefault(item, 0);
            if (added > 0) boxes.items.merge(item, added, Math::addExact);
        });
        managedBeforePacking = null;
        range = null;
        return settle(goods, receipt.remaining());
    }

    private TaskModuleResult settle(Load load, Map<String, Integer> left) {
        if (!left.isEmpty()) planReturns(load, left);
        load.items.clear();
        load.sources.clear();
        load.hasLoose = false;
        return progress();
    }

    private List<ContainerTarget> destinations(Load load) {
        var targets = load == goods ? overflow : empties;
        if (load.hasLoose) return targets;
        return targets.stream().filter(t -> !fullBoxes.contains(t.physicalPosition())).toList();
    }

    private boolean canDeliver(Map<String, Integer> items) {
        if (context.inventory().observe().isEmpty()) return false;
        var managed = context.workspace().managedItems();
        if (items.entrySet().stream()
                .anyMatch(e -> managed.getOrDefault(e.getKey(), 0) < e.getValue())) return false;
        return context.inventory().backpackContents()
                .filter(pack -> pack.availableFrom(items).equals(items)).isPresent();
    }

    private void planReturns(Load load, Map<String, Integer> remaining) {
        // Settle matching items in pickup order, giving newly emptied shells first priority.
        var left = new LinkedHashMap<>(remaining);
        for (var source : load.sources.reversed().entrySet()) {
            var batch = new LinkedHashMap<String, Integer>();
            source.getValue().forEach((key, count) -> {
                int n = Math.min(count, left.getOrDefault(key, 0));
                if (n > 0) {
                    batch.put(key, n);
                    left.merge(key, -n, Integer::sum);
                }
            });
            if (!batch.isEmpty()) returns.addLast(new Return(source.getKey(), batch));
        }
        int shells = left.values().stream().mapToInt(Integer::intValue).sum();
        if (shells > 0) issues.add("空盒仓库未能接收，背包仍有 " + shells + " 个空盒");
    }

    private TaskModuleResult finishReturn() {
        var result = sorting.tick();
        if (pending(result) || !result.unconfirmed().isEmpty()) return result;
        var source = returns.removeFirst().source();
        sorting = null;
        if (result.state() == TaskModuleState.SUCCEEDED && observed != null) {
            context.workspace().warehouse().observe(source, CacheSnapshot.from(observed));
            issues.add("接收区空间不足或不可用，余货已退回 " + source.position());
        } else {
            context.workspace().warehouse().forget(source);
            issues.add("余货已退回，原箱排列待核对 " + source.position());
        }
        return progress();
    }

    private TaskModuleResult progress() {
        if (!isEmpty()) return TaskModuleResult.running("正在分批送存整理物品");
        return issues.isEmpty() ? TaskModuleResult.succeeded("已送存本批整理物品")
                : TaskModuleResult.failed(String.join("，", issues));
    }

    private static boolean pending(TaskModuleResult result) {
        return result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING;
    }
}
