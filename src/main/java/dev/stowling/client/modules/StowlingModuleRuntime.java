package dev.stowling.client.modules;

import com.stowling.modules.cache.TrustPolicy;
import com.stowling.modules.category.CategoryLayoutController;
import com.stowling.modules.category.CategoryLayoutRequest;
import com.stowling.modules.category.CategoryLayoutResult;
import com.stowling.modules.category.CategoryLayoutState;
import com.stowling.modules.scan.ScanStatus;
import com.stowling.modules.scheduler.CacheRefreshTask;
import com.stowling.modules.scheduler.MinecraftSchedulerServices;
import com.stowling.modules.scheduler.SchedulerController;
import com.stowling.modules.scheduler.SchedulerState;
import com.stowling.modules.scheduler.SchedulerSubmissionResult;
import com.stowling.modules.scheduler.SchedulerTaskRequest;
import com.stowling.modules.scheduler.TaskPriority;
import com.stowling.modules.scheduler.TaskResource;
import com.stowling.modules.warehouse.Warehouse;
import dev.stowling.control.InventoryInfo;
import dev.stowling.inventory.WarehouseInventory;
import dev.stowling.v2.control.CategoryScanRequest;
import dev.stowling.v2.scan.CategoryScanResult;
import dev.stowling.v2.control.SyncVersionTracker;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.runtime.TaskRunCoordinator;
import dev.stowling.v2.runtime.TaskRunSnapshot;
import dev.stowling.v2.runtime.TaskSchedulerPort;
import java.time.Clock;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

public final class StowlingModuleRuntime implements AutoCloseable, TaskSchedulerPort {
    private final Minecraft minecraft;
    private final SyncVersionTracker versions = new SyncVersionTracker();
    private final LiveCacheStore store = new LiveCacheStore(
            () -> versions.changed(SyncVersionTracker.Domain.WAREHOUSE));
    private final Warehouse warehouse = new Warehouse(store, TrustPolicy.DEFAULT, 0.75);
    private final WarehouseViewAdapter views = new WarehouseViewAdapter(store);
    private final MinecraftSchedulerServices services;
    private final SchedulerController scheduler;
    private final CategoryLayoutController categoryScanner;
    private PendingScan pendingScan;
    private final TaskRunCoordinator coordinator;
    private volatile AppConfig config = AppConfig.empty();
    private AppConfig applied;
    private volatile Identifier dimension;

    public StowlingModuleRuntime(Minecraft minecraft) {
        this.minecraft = minecraft;
        services = new MinecraftSchedulerServices(minecraft, warehouse);
        scheduler = new SchedulerController(services);
        categoryScanner = new CategoryLayoutController(minecraft);
        scheduler.register(CacheRefreshTask.factory());
        coordinator = new TaskRunCoordinator(this, () -> dimension != null, Clock.systemUTC(),
                versions);
    }

    public TaskRunCoordinator coordinator() {
        return coordinator;
    }

    public void configure(AppConfig updated) {
        config = updated;
    }

    public List<InventoryInfo> inventory() {
        return views.inventory();
    }

    public WarehouseInventory warehouse(boolean force) {
        var current = dimension;
        return views.warehouse(config, current == null ? null : current.toString());
    }

    public CategoryScanResult scanCategoryZone(CategoryScanRequest request) {
        if (minecraft.isSameThread()) {
            throw new IllegalStateException("不能在客户端主线程直接等待扫描完成");
        }
        CategoryLayoutRequest moduleRequest = CategoryLayoutBridge.toModuleRequest(request);
        CompletableFuture<CategoryLayoutResult> future = new CompletableFuture<>();
        synchronized (this) {
            if (pendingScan != null) {
                throw new IllegalStateException("已有分类区扫描正在进行，请稍后再试");
            }
            pendingScan = new PendingScan(moduleRequest, future, false);
        }
        try {
            CategoryLayoutResult result = future.get(15, TimeUnit.SECONDS);
            return CategoryLayoutBridge.toPanelResult(request, result, UUID.randomUUID());
        } catch (java.util.concurrent.TimeoutException exception) {
            synchronized (this) {
                if (pendingScan != null && pendingScan.future() == future) {
                    categoryScanner.cancel();
                    pendingScan = null;
                }
            }
            throw new IllegalStateException("分类区扫描超过 15 秒未完成，请重试", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("分类区扫描被中断", exception);
        } catch (java.util.concurrent.ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("分类区扫描失败", cause);
        }
    }

    public void tick() {
        if (minecraft.level == null || minecraft.player == null) {
            if (dimension != null) {
                close();
            }
            return;
        }
        var current = minecraft.level.dimension().identifier();
        if (!current.equals(dimension)) {
            if (dimension != null) {
                coordinator.leaveWorld();
            }
            dimension = current;
            versions.changed(SyncVersionTracker.Domain.WAREHOUSE);
        }
        var updated = config;
        if (applied != updated) {
            if (applied == null || !applied.categoryZones().equals(updated.categoryZones())) {
                views.syncLayout(updated, warehouse);
            }
            applied = updated;
        }
        tickCategoryScan();
        coordinator.tick();
    }

    private synchronized void tickCategoryScan() {
        if (pendingScan == null) {
            return;
        }
        if (!pendingScan.started()) {
            if (!categoryScanner.start(pendingScan.request())) {
                completeCategoryScan(categoryScanner.getState());
                return;
            }
            pendingScan = new PendingScan(pendingScan.request(), pendingScan.future(), true);
        }
        categoryScanner.tick();
        CategoryLayoutState state = categoryScanner.getState();
        if (state.status() != ScanStatus.IN_PROGRESS) {
            completeCategoryScan(state);
        }
    }

    private void completeCategoryScan(CategoryLayoutState state) {
        PendingScan active = pendingScan;
        pendingScan = null;
        if (active == null) {
            return;
        }
        if (state.status() == ScanStatus.SUCCESS && state.result() != null) {
            active.future().complete(state.result());
        } else {
            String reason = state.reason() == null || state.reason().isBlank()
                    ? "分类区扫描失败" : state.reason();
            active.future().completeExceptionally(new IllegalStateException(reason));
        }
    }

    private record PendingScan(CategoryLayoutRequest request,
            CompletableFuture<CategoryLayoutResult> future, boolean started) {}

    @Override
    public SchedulerSubmissionResult submit(AppConfig source, TaskDefinition task,
            TaskRunSnapshot run) {
        var parameters = RefreshCacheAreaResolver.resolve(source, task, dimension);
        var priority = switch (run.priority()) {
            case BACKGROUND -> TaskPriority.LOW;
            case NORMAL -> TaskPriority.NORMAL;
            case URGENT -> TaskPriority.URGENT;
        };
        var resources = Set.of(TaskResource.MOVEMENT, TaskResource.SCAN, TaskResource.CONTAINER,
                TaskResource.WAREHOUSE);
        return scheduler.submit(new SchedulerTaskRequest(run.runId().toString(),
                CacheRefreshTask.TYPE, priority, resources, parameters));
    }

    @Override
    public void cancel(UUID runId) {
        scheduler.cancel(runId.toString());
    }

    @Override
    public SchedulerState advance() {
        scheduler.tick();
        return scheduler.getState();
    }

    @Override
    public synchronized void close() {
        if (pendingScan != null) {
            categoryScanner.cancel();
            pendingScan.future().completeExceptionally(new IllegalStateException("世界连接已关闭"));
            pendingScan = null;
        }
        dimension = null;
        coordinator.leaveWorld();
        warehouse.clear();
        applied = null;
        versions.changed(SyncVersionTracker.Domain.WAREHOUSE);
    }
}
