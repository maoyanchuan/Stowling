package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.model.ResourceReference;
import java.util.List;
import java.util.Map;

/** Adapts the cache cycle's lifecycle to one warehouse receipt per unload. */
final class WarehousePickupDeposit {
    private final TaskExecutionContext context;
    private final ResourceReference cache;
    private PickupDeposit active;
    private boolean full;

    WarehousePickupDeposit(TaskExecutionContext context, ResourceReference cache, List<ContainerTarget> ignored) {
        this.context = context;
        this.cache = cache;
    }

    void beginUnload() {
        full = false;
    }

    boolean allCachesFull() { return full; }

    boolean inFlight() { return active != null; }

    boolean cancelApproach() {
        active.requestStop();
        // Only the warehouse can confirm when movement and any open transfer have settled.
        return false;
    }

    TaskModuleResult deposit(Map<String, Integer> requested) {
        if (full) return TaskModuleResult.failed("所有缓存均已满，余物保留在背包");
        try {
            active = new PickupDeposit(context, cache, requested);
        } catch (IllegalArgumentException e) {
            return TaskModuleResult.failed(e.getMessage());
        }
        return poll();
    }

    TaskModuleResult poll() {
        var result = active.tick();
        if (result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING) return result;
        full = active.rangeFull();
        context.workspace().recordCacheUpdate(cache.uuid(), Math.toIntExact(active.confirmed()));
        active = null;
        if (result.state() != TaskModuleState.SUCCEEDED || !result.unconfirmed().isEmpty()) {
            return new TaskModuleResult(TaskModuleState.FAILED, result.message() + "；已停止继续拾取，余物保留在背包",
                    result.unconfirmed(), result.unreachableTarget());
        }
        return TaskModuleResult.running("本批存入已确认，继续核对新增拾取与剩余未锁定物品");
    }
}
