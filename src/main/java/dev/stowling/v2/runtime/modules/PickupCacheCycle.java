package dev.stowling.v2.runtime.modules;

import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.TaskStep;

/** Collects a full or complete batch, unloads unprotected cargo, then checks the area again. */
final class PickupCacheCycle implements TaskModuleExecutor {
    private final TaskExecutionContext context;
    private final TaskStep step;
    private final ResourceReference cache;
    private DroppedItemCollectionEngine collection;
    private WarehousePickupDeposit deposits;
    private ManageCacheIntakeModule intake;
    private boolean stopping;
    private TaskModuleResult terminal;

    PickupCacheCycle(TaskExecutionContext context, TaskStep step) {
        this.context = context;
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
        if (intake != null) {
            var result = intake.tick();
            if (result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING) return result;
            intake = null;
            if (result.state() != TaskModuleState.SUCCEEDED || !result.unconfirmed().isEmpty()) {
                context.containerTransfers().finishPickupCacheDeposit();
                return terminal = result;
            }
            if (stopping) return finish("缓存处理已安全停止", false);
            collection = CollectDroppedItemsModule.createEngine(context, step, true);
            return TaskModuleResult.running("本批已存入，重新检测掉落物");
        }
        if (deposits.inFlight()) {
            if (stopping && deposits.cancelApproach()) return finish("已在缓存开箱前停止", false);
            return handle(deposits.poll());
        }
        if (stopping) return finish("拾取与缓存存放已安全停止", false);
        if (!refreshCargo()) return finish("无法读取缓存存入前的真实背包", true);
        if (context.inventory().unlockedItems().isEmpty()) {
            dev.stowling.v2.runtime.TaskTrace.milestone("本批未锁定物品已存入缓存");
            context.containerTransfers().finishPickupCacheDeposit();
            collection = CollectDroppedItemsModule.createEngine(context, step, true);
            return TaskModuleResult.running("本轮未锁定物品已存完，重新检测掉落物");
        }
        return handle(deposits.deposit(context.inventory().unlockedItems()));
    }

    private TaskModuleResult handle(TaskModuleResult result) {
        if (result.state() == TaskModuleState.FAILED) {
            finish(result.message(), true);
            terminal = result;
        }
        return result;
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
        collection.endMovement();
        collection = null;
        if (deposits == null || step.parameters().containsKey("cacheIntakeMode")) {
            var scan = CacheLocations.scan(context, cache, TaskModuleSupport.containerTypes(step),
                    TaskModuleSupport.integerParameter(step, TaskModuleIds.MAX_VOLUME,
                            TaskModuleSupport.DEFAULT_SCAN_VOLUME), false);
            if (!scan.succeeded()) return finish(scan.message(), true);
            deposits = new WarehousePickupDeposit(context, cache, scan.containers());
            context.workspace().refreshContainerScan(cache.uuid(), scan);
        }
        if (step.parameters().containsKey("cacheIntakeMode")) {
            intake = new ManageCacheIntakeModule(context, step);
            return TaskModuleResult.running("准备按缓存设置存入");
        }
        deposits.beginUnload();
        return TaskModuleResult.running("本轮拾取结束，准备存入全部未锁定物品");
    }

    private boolean allCachesFull() {
        return deposits != null && deposits.allCachesFull();
    }

    private TaskModuleResult failFullCaches() {
        return finish("所有缓存均已满，已停止继续拾取；未存物品保留在背包", true);
    }

    private boolean refreshCargo() {
        if (context.inventory().observe().isEmpty()) return false;
        context.inventory().claimAllUnprotectedForCollection(context.workspace().inventoryAccount());
        return true;
    }

    private TaskModuleResult finish(String message, boolean failed) {
        if (collection != null) collection.endMovement();
        context.containerTransfers().finishPickupCacheDeposit();
        if (failed) context.workspace().retainPickupCargoOnFailure();
        terminal = failed ? TaskModuleResult.failed(message) : TaskModuleResult.succeeded(message);
        return terminal;
    }

    @Override
    public void requestStop() {
        stopping = true;
        if (collection != null) collection.requestStop();
        if (intake != null) intake.requestStop();
    }

    @Override
    public boolean safeToStop() {
        return (intake == null || intake.safeToStop()) && (deposits == null || !deposits.inFlight()) && (collection == null || collection.safeToStop());
    }

    @Override
    public void cancel() {
        requestStop();
        if (safeToStop()) finish("拾取与缓存存放已取消", false);
    }
}
