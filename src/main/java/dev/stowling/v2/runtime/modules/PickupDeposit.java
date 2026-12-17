package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerApproach;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.v2.model.ContainerInteraction;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One unload. The warehouse owns every multi-container visit and its ledger. */
final class PickupDeposit {
    private final TaskExecutionContext context;
    private final ResourceReference destination;
    private final String dimension;
    private final Map<String, Integer> items = new LinkedHashMap<>();
    private final Map<String, Integer> stackLimits = new LinkedHashMap<>();
    private WarehouseModule.Transfer warehouse;
    private ContainerTarget chest;
    private ContainerApproach approach;
    private TaskModuleExecutor interaction;
    private ContainerInteraction request;
    private int confirmed;
    private boolean stopping;

    PickupDeposit(TaskExecutionContext context, ResourceReference destination, String dimension,
            Map<String, Integer> cargo) {
        this.context = context;
        this.destination = destination;
        this.dimension = dimension;
        cargo.forEach((key, count) -> items.merge(ItemIdentity.base(key), count, Math::addExact));
        for (var slot : context.inventory().current().orElseThrow().slots()) {
            if (cargo.containsKey(slot.key())) {
                stackLimits.merge(ItemIdentity.base(slot.key()), slot.maxCount(), Math::min);
            }
        }
    }

    int confirmed() {
        return warehouse == null ? confirmed : warehouse.quantities().confirmed().values().stream()
                .mapToInt(Integer::intValue).sum();
    }

    TaskModuleResult tick() {
        if (warehouse != null) return warehouse.tick();
        if (interaction != null) return settle(interaction.tick());
        if (stopping || items.isEmpty()) return TaskModuleResult.succeeded("存箱已结束");
        if (destination.type() != ResourceType.COORDINATE) {
            List<ContainerTarget> candidates = new ArrayList<>();
            var refs = destination.type() == ResourceType.WAREHOUSE
                    ? context.warehouses().get(destination.uuid()).members() : List.of(destination.encode());
            for (String member : refs) {
                var ref = ResourceReference.parse(member);
                if (ref.type() == ResourceType.COORDINATE) {
                    var point = ResourceReferenceSupport.coordinate(context, ref);
                    if (TaskModuleSupport.dimensionMatches(context, point)) {
                        candidates.add(ResourceReferenceSupport.coordinateContainer(context, ref, "仓库容器"));
                    }
                } else {
                    var scan = context.pickupScan().containers(ResourceReferenceSupport.region(context, ref), dimension);
                    if (!scan.succeeded()) return TaskModuleResult.failed(scan.error());
                    candidates.addAll(PickupScan.targets(scan));
                }
            }
            if (candidates.isEmpty()) return TaskModuleResult.failed("目标范围内没有可用容器");
            var list = items.entrySet().stream().map(entry -> new WarehouseModule.Item(entry.getKey(),
                    entry.getValue(), stackLimits.get(entry.getKey()))).toList();
            var ordered = new ArrayList<>(WarehouseRoute.order(context, ContainerTarget.distinct(candidates), t -> t));
            // Defer only a recently verified full bin with no matching stack. Always keep it as a fallback.
            var stock = context.workspace().warehouse();
            var unlikely = new java.util.HashSet<ContainerTarget>();
            for (var bin : ordered) {
                if (stock.advice(bin).due()) continue;
                stock.recorded(bin).filter(s -> s.occupiedSlots() == s.slots()
                        && s.counts().keySet().stream().noneMatch(k -> items.containsKey(ItemIdentity.base(k))))
                        .ifPresent(s -> unlikely.add(bin));
            }
            ordered.sort(java.util.Comparator.comparing(unlikely::contains));
            warehouse = context.storageAutomation().warehouseManagement(context).deposit(ordered, list);
            return warehouse.start();
        }
        if (chest == null) {
            chest = ResourceReferenceSupport.coordinateContainer(context, destination, "存入容器");
            approach = ContainerApproach.explicit(context.navigation(), chest, false);
        }
        if (approach != null) {
            switch (approach.tick()) {
                case NAVIGATING -> { return TaskModuleResult.running("正在前往目标容器"); }
                case FAILED -> { return TaskModuleResult.failed("无法到达目标容器"); }
                case ARRIVED -> approach = null;
            }
        }
        var item = items.entrySet().iterator().next();
        request = new ContainerInteraction(ContainerInteraction.Operation.DEPOSIT, destination,
                item.getKey(), item.getValue());
        interaction = context.storageAutomation().interact(context, chest, request);
        return settle(interaction.start());
    }

    private TaskModuleResult settle(TaskModuleResult result) {
        if (result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING) return result;
        interaction = null;
        var receipt = result.containerReceipt();
        if (receipt == null) return TaskModuleResult.unconfirmed("未收到存箱回执：" + result.message(),
                Map.of(request.itemId(), request.count()));
        context.workspace().consumeDeposit("managed", receipt.transferred(), Map.of());
        confirmed += receipt.confirmedCount();
        if (receipt.unknownCount() > 0) return TaskModuleResult.unconfirmed(result.message(), receipt.unconfirmed());
        if (receipt.remainingCount() > 0 || result.state() == TaskModuleState.FAILED) {
            return TaskModuleResult.failed(result.message());
        }
        items.remove(request.itemId());
        return items.isEmpty() ? TaskModuleResult.succeeded("已确认存入")
                : TaskModuleResult.running("已确认当前物品，继续存入");
    }

    void requestStop() {
        stopping = true;
        if (warehouse != null) warehouse.requestStop();
        if (approach != null) approach.cancel();
        if (interaction != null) interaction.requestStop();
    }
}
