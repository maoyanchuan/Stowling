package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferResult;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.TaskStep;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Collects a full or complete batch, unloads unprotected cargo, then checks the area again. */
final class PickupCacheCycle implements TaskModuleExecutor {
    private final TaskExecutionContext context;
    private final boolean allowFullInventoryOpenFallback;
    private final TaskStep step;
    private final ResourceReference cache;
    private final Set<ContainerTarget> unavailable = new HashSet<>();
    private final Set<ContainerTarget> fullCaches = new HashSet<>();
    private DroppedItemCollectionEngine collection;
    private List<ContainerTarget> containers;
    private ContainerTarget target;
    private Map<String, Integer> requested = Map.of();
    private boolean inFlight;
    private boolean stopping;
    private TaskModuleResult terminal;

    PickupCacheCycle(TaskExecutionContext context, TaskStep step) {
        this.context = context;
        allowFullInventoryOpenFallback = TaskModuleSupport.booleanParameter(step,
                ConfigValidator.PICKUP_FULL_INVENTORY_OPEN_FALLBACK, false);
        this.step = step;
        cache = ResourceReference.parse(step.parameters().get(ConfigValidator.CACHE_LOCATION_REF));
        collection = CollectDroppedItemsModule.createEngine(context, step, true);
    }

    @Override
    public TaskModuleResult start() {
        return tick();
    }

    @Override
    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (collection != null) return collect();
        if (inFlight) return confirmDeposit(context.containerTransfers().pollDeposit());
        if (stopping) return finish("拾取与缓存存放已安全停止", false);
        if (!refreshCargo()) return finish("无法读取缓存存入前的真实背包", true);
        if (context.inventory().unlockedItems().isEmpty()) {
            context.containerTransfers().finishPickupCacheDeposit();
            collection = CollectDroppedItemsModule.createEngine(context, step, true);
            return TaskModuleResult.running("本轮未锁定物品已存完，重新检测掉落物");
        }
        if (target == null) {
            target = containers.stream().filter(candidate -> !unavailable.contains(candidate)
                            && !fullCaches.contains(candidate))
                    .min(Comparator.<ContainerTarget>comparingInt(candidate ->
                            context.navigation().isWithinInteractionRange(candidate.position(),
                                    candidate.standingArea(), false) ? 0 : 1)
                            .thenComparing(context.storageAutomation().pickupCacheOrder()))
                    .orElse(null);
            if (target == null) {
                if (allCachesFull()) return failFullCaches();
                return finish(context.workspace().errorSkipEnabled()
                        ? "缓存容量不足或容器不可用，已停止拾取，准备收尾"
                        : "缓存容量不足或容器不可用，未存物品保留在背包，已停止继续拾取", true);
            }
        }
        requested = context.inventory().unlockedItems();
        dev.stowling.v2.runtime.TaskTrace.event("DECISION", "pickup.cache.select",
                "target=" + target.position() + "; standingArea=" + target.standingArea()
                        + "; knownFull=" + fullCaches.size() + "; unavailable=" + unavailable.size()
                        + "; requested=" + requested, 0, false);
        inFlight = true;
        return confirmDeposit(context.containerTransfers().startPickupCacheDeposit(
                target, requested, allowFullInventoryOpenFallback));
    }

    private TaskModuleResult collect() {
        if (!stopping && allCachesFull() && collection.hasRemainingDrops()) {
            return failFullCaches();
        }
        TaskModuleResult result = collection.tick();
        if (stopping && collection.safeToStop()) {
            return finish("拾取已停止，交由任务收尾处理背包", false);
        }
        if (result.state() == TaskModuleState.FAILED) return finish(result.message(), true);
        if (result.state() != TaskModuleState.SUCCEEDED) return result;
        if (!refreshCargo()) return finish("无法读取拾取后的真实背包", true);
        if (context.inventory().unlockedItems().isEmpty()) {
            return finish("掉落物已全部消失，未锁定物品已全部存入缓存", false);
        }
        collection = null;
        if (containers == null) {
            var scan = CacheLocations.scan(context, cache, TaskModuleSupport.containerTypes(step),
                    TaskModuleSupport.integerParameter(step, TaskModuleIds.MAX_VOLUME,
                            TaskModuleSupport.DEFAULT_SCAN_VOLUME), false);
            if (!scan.succeeded()) return finish(scan.message(), true);
            containers = scan.containers();
            context.workspace().refreshContainerScan(cache.uuid(), scan);
        }
        unavailable.clear();
        target = null;
        return TaskModuleResult.running("本轮拾取结束，准备存入全部未锁定物品");
    }

    private boolean allCachesFull() {
        return containers != null && !containers.isEmpty() && fullCaches.containsAll(containers);
    }

    private TaskModuleResult failFullCaches() {
        return finish(context.workspace().errorSkipEnabled()
                ? "所有缓存均已满，已停止拾取，准备收尾"
                : "所有缓存均已满，已停止继续拾取；未存物品保留在背包", true);
    }

    private boolean refreshCargo() {
        if (context.inventory().observe().isEmpty()) return false;
        context.inventory().claimAllUnprotectedForCollection(context.workspace().inventoryAccount());
        return true;
    }

    private TaskModuleResult confirmDeposit(ContainerTransferResult result) {
        if (result.state() == ContainerTransferState.PENDING) {
            return TaskModuleResult.waiting(result.message());
        }
        inFlight = false;
        boolean full = context.containerTransfers().isPickupCacheFull(target);
        if (full) fullCaches.add(target);
        Map<String, Integer> deposited = new LinkedHashMap<>();
        requested.forEach((key, count) -> {
            int moved = count - result.remaining().getOrDefault(key, 0);
            if (moved > 0) deposited.put(key, moved);
        });
        if (!result.transferred().isEmpty()) {
            deposited.clear();
            deposited.putAll(result.transferred());
        }
        context.workspace().consumeDeposit("managed", deposited, Map.of());
        dev.stowling.v2.runtime.TaskTrace.event("DECISION", "pickup.cache.result",
                "target=" + target.position() + "; state=" + result.state()
                        + "; reason=" + result.message() + "; full=" + full
                        + "; deposited=" + deposited + "; remaining=" + result.remaining(),
                0, false);
        context.workspace().recordCacheTransfer(target, deposited, false);
        context.workspace().progress().recordDelivery(target.position(), deposited);
        if (!deposited.isEmpty()) {
            context.workspace().recordCacheUpdate(cache.uuid(),
                    deposited.values().stream().mapToInt(Integer::intValue).sum());
        }
        if (result.state() == ContainerTransferState.FAILED || deposited.isEmpty() || full) {
            unavailable.add(target);
            target = null;
        }
        if (result.state() == ContainerTransferState.FAILED) {
            return finish(result.message() + (context.workspace().errorSkipEnabled()
                    ? "；已停止拾取，准备收尾" : "；已停止继续拾取，余物保留在背包"), true);
        }
        return TaskModuleResult.running("本批存入已确认，继续核对新增拾取与剩余未锁定物品");
    }

    private TaskModuleResult finish(String message, boolean failed) {
        context.navigation().cancel();
        context.containerTransfers().finishPickupCacheDeposit();
        if (failed) {
            if (!context.workspace().errorSkipEnabled()) {
                context.workspace().retainPickupCargoOnFailure();
            } else if (allCachesFull()) {
                context.workspace().recordFullPickupCaches(fullCaches);
            }
        }
        terminal = failed ? TaskModuleResult.failed(message) : TaskModuleResult.succeeded(message);
        return terminal;
    }

    @Override
    public void requestStop() {
        stopping = true;
        if (collection != null) collection.requestStop();
    }

    @Override
    public boolean safeToStop() {
        return !inFlight && (collection == null || collection.safeToStop());
    }

    @Override
    public void cancel() {
        requestStop();
        if (safeToStop()) finish("拾取与缓存存放已取消", false);
    }
}
