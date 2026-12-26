package dev.stowling.client.modules;

import com.stowling.modules.cache.TrustPolicy;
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
import dev.stowling.v2.control.SyncVersionTracker;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.runtime.TaskRunCoordinator;
import dev.stowling.v2.runtime.TaskRunSnapshot;
import dev.stowling.v2.runtime.TaskSchedulerPort;
import java.time.Clock;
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
    private final TaskRunCoordinator coordinator;
    private volatile AppConfig config = AppConfig.empty();
    private AppConfig applied;
    private volatile Identifier dimension;

    public StowlingModuleRuntime(Minecraft minecraft) {
        this.minecraft = minecraft;
        services = new MinecraftSchedulerServices(minecraft, warehouse);
        scheduler = new SchedulerController(services);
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
        coordinator.tick();
    }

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
    public void close() {
        dimension = null;
        coordinator.leaveWorld();
        warehouse.clear();
        applied = null;
        versions.changed(SyncVersionTracker.Domain.WAREHOUSE);
    }
}
