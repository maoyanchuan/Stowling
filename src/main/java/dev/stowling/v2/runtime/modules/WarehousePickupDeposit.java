package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerApproach;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferResult;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.v2.model.ResourceReference;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One pickup cache scope. Full containers stay excluded across unloads in this run. */
final class WarehousePickupDeposit {
    private final TaskExecutionContext context;
    private final ResourceReference cache;
    private final List<ContainerTarget> containers;
    private final Set<ContainerTarget> unavailable = new HashSet<>();
    private final Set<ContainerTarget> fullCaches = new HashSet<>();
    private ContainerTarget target;
    private WarehouseAccess transfer;
    private boolean inFlight;

    WarehousePickupDeposit(TaskExecutionContext context, ResourceReference cache, List<ContainerTarget> containers) {
        this.context = context;
        this.cache = cache;
        this.containers = containers;
    }

    void beginUnload() {
        unavailable.clear();
        target = null;
    }

    boolean allCachesFull() {
        return !containers.isEmpty() && fullCaches.containsAll(containers);
    }

    boolean inFlight() {
        return inFlight;
    }

    boolean cancelApproach() {
        if (!context.containerTransfers().cancelApproach()) return false;
        inFlight = false;
        return true;
    }

    TaskModuleResult poll() {
        return confirmDeposit(transfer.pollDeposit("managed"));
    }

    TaskModuleResult deposit(Map<String, Integer> requested) {
        if (target == null) {
            target = containers.stream().filter(candidate -> !unavailable.contains(candidate)
                            && !fullCaches.contains(candidate))
                    .min(Comparator.<ContainerTarget>comparingInt(candidate ->
                            ContainerApproach.inPickupRange(context.navigation(), candidate) ? 0 : 1)
                            .thenComparing(context.storageAutomation().pickupCacheOrder()))
                    .orElse(null);
            if (target == null) {
                if (allCachesFull()) return TaskModuleResult.failed("所有缓存均已满，已停止继续拾取；未存物品保留在背包");
                return TaskModuleResult.failed("缓存容量不足或容器不可用，未存物品保留在背包，已停止继续拾取");
            }
        }
        transfer = new WarehouseAccess(context, target);
        dev.stowling.v2.runtime.TaskTrace.event("DECISION", "pickup.cache.select",
                "target=" + target.position() + "; standingArea=" + target.standingArea()
                        + "; knownFull=" + fullCaches.size() + "; unavailable=" + unavailable.size()
                        + "; requested=" + requested, 0, false);
        inFlight = true;
        return confirmDeposit(transfer.startDeposit("managed", requested, WarehouseAccess.DepositMode.PICKUP_CACHE, context.workspace().pickupCacheOpenHandReselectEnabled()));
    }

    private TaskModuleResult confirmDeposit(ContainerTransferResult result) {
        if (result.state() == ContainerTransferState.PENDING) {
            return TaskModuleResult.waiting(result.message());
        }
        inFlight = false;
        boolean full = context.containerTransfers().isPickupCacheFull(target);
        if (full) fullCaches.add(target);
        Map<String, Integer> deposited = result.transferred();
        dev.stowling.v2.runtime.TaskTrace.event("DECISION", "pickup.cache.result",
                "target=" + target.position() + "; state=" + result.state()
                        + "; reason=" + result.message() + "; full=" + full
                        + "; deposited=" + deposited + "; remaining=" + result.remaining(),
                0, false);
        if (!deposited.isEmpty()) {
            context.workspace().recordCacheUpdate(cache.uuid(),
                    deposited.values().stream().mapToInt(Integer::intValue).sum());
        }
        if (result.state() == ContainerTransferState.FAILED || deposited.isEmpty() || full) {
            unavailable.add(target);
            target = null;
        }
        if (result.state() == ContainerTransferState.FAILED) {
            return new TaskModuleResult(TaskModuleState.FAILED, result.message() + "；已停止继续拾取，余物保留在背包", result.unconfirmed());
        }
        return TaskModuleResult.running("本批存入已确认，继续核对新增拾取与剩余未锁定物品");
    }

}
