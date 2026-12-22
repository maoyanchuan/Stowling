package dev.stowling.v2.runtime.modules;

import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.model.ResourceReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** One fixed batch of unlocked cargo. The range transfer owns every physical action. */
final class PickupDeposit {
    private final WarehouseModule.RangeTransfer transfer;
    private boolean started;
    private boolean stopping;

    PickupDeposit(TaskExecutionContext context, ResourceReference destination, Map<String, Integer> cargo) {
        var policy = context.workspace().cleanupPolicy();
        var sources = new ArrayList<ResourceReference>();
        var warehouse = policy.emptyBoxWarehouse();
        if (warehouse != null && warehouse.enabled()) {
            sources.add(ResourceReference.parse(warehouse.warehouseRef()));
        }
        policy.emptyBoxRefs().forEach(ref -> sources.add(ResourceReference.parse(ref)));
        AreaBounds area = null;
        if (policy.packingPositionRef() != null) {
            var point = ResourceReferenceSupport.coordinate(context, ResourceReference.parse(policy.packingPositionRef()));
            if (!CacheLocations.inCurrentDimension(context, point)) {
                throw new IllegalArgumentException("放盒点 " + point.name() + " 不在当前维度");
            }
            area = new AreaBounds(point.x(), point.y(), point.z(), point.x(), point.y(), point.z());
        }
        var request = new WarehouseModule.RangeDeposit(null, List.of(destination), sources,
                area, true, RegionStorageMode.NORMAL, true, true, cargo);
        transfer = context.storageAutomation().warehouseManagement(context).depositRange(request);
    }

    long confirmed() { return transfer.confirmedTotal(); }

    boolean rangeFull() { return transfer.rangeFull(); }

    TaskModuleResult tick() {
        var result = started ? transfer.tick() : transfer.start();
        started = true;
        if (result.state() != TaskModuleState.FAILED) return result;
        return new TaskModuleResult(result.state(), transfer.failureReason().orElse(result.message()),
                result.unconfirmed(), result.unreachableTarget());
    }

    void requestStop() {
        if (!stopping) transfer.requestStop();
        stopping = true;
    }
}
