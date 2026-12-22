package dev.stowling.v2.runtime.modules;

import dev.stowling.v2.model.ContainerInteraction;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ShulkerOperationsPort.RecoverRequest;
import dev.stowling.automation.ShulkerOperationsPort.RecoveredBox;
import dev.stowling.automation.ShulkerOperationsPort.RecoveryFailureReason;
import dev.stowling.automation.ShulkerOperationsPort.ShulkerHandle;
import dev.stowling.automation.DroppedItem;
import dev.stowling.automation.PickupReceipt;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.model.TaskCleanupRouting;
import java.util.Comparator;
import java.util.function.Consumer;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Shared storage and cleanup actions; independent of the task that invokes them. */
public interface StorageAutomationPort {
    StorageAutomationPort UNAVAILABLE = new StorageAutomationPort() {
        @Override
        public TaskModuleExecutor deposit(TaskExecutionContext context, ContainerTarget target,
                Map<String, Integer> items) {
            throw new IllegalStateException("当前环境不支持潜影盒打包");
        }

        @Override
        public TaskModuleExecutor cleanup(TaskExecutionContext context) {
            throw new IllegalStateException("当前环境不支持全局收尾");
        }
    };

    record ShulkerPolicy(boolean avoidEntities, boolean requireSameLevelRecoveryStand,
            boolean standBeforePlace, boolean reselectOnPreClickInvalid, boolean avoidDroppedItems,
            boolean excludeLockedSlots) {}

    TaskModuleExecutor deposit(TaskExecutionContext context, ContainerTarget target,
            Map<String, Integer> items);

    default TaskModuleExecutor interact(TaskExecutionContext context, ContainerTarget target,
            ContainerInteraction request) {
        throw new IllegalStateException("当前环境不支持容器交互");
    }

    default TaskModuleExecutor withdrawUpTo(TaskExecutionContext context, ContainerTarget target,
            CountedWithdrawal request, java.util.function.Consumer<CountedWithdrawal.Receipt> settled) {
        throw new IllegalStateException("当前环境不支持指定单箱定量取出");
    }

    enum BatchRecoveryStatus { ALL_RECOVERED, RECOVERY_SPACE_EXHAUSTED, UNCONFIRMED, STOPPED }
    record BatchRecoveryResult(BatchRecoveryStatus status, List<RecoveredBox> recoveredItems,
            ShulkerHandle unconfirmedHandle, RecoveryFailureReason reason, List<ShulkerHandle> remainingHandles,
            Map<String, Integer> unconfirmedDeposit) {
        public BatchRecoveryResult {
            recoveredItems = List.copyOf(recoveredItems);
            remainingHandles = List.copyOf(remainingHandles);
            unconfirmedDeposit = Map.copyOf(unconfirmedDeposit);
        }
        public BatchRecoveryResult(BatchRecoveryStatus status, List<RecoveredBox> recoveredItems,
                ShulkerHandle unconfirmedHandle, RecoveryFailureReason reason, List<ShulkerHandle> remainingHandles) {
            this(status, recoveredItems, unconfirmedHandle, reason, remainingHandles, Map.of());
        }
    }

    default TaskModuleExecutor recoverShulkers(TaskExecutionContext context, RecoverRequest request,
            List<ContainerTarget> depositRange, java.util.function.Consumer<BatchRecoveryResult> settled) {
        throw new UnsupportedOperationException("当前环境不支持整批收盒");
    }

    TaskModuleExecutor cleanup(TaskExecutionContext context);

    default TaskModuleExecutor returnManagedItems(TaskExecutionContext context,
            ResourceReference cacheLocation) {
        throw new IllegalStateException("当前环境不支持按指定缓存范围归还托管物品");
    }

    default WarehouseStock warehouse(TaskRunWorkspace workspace) {
        return workspace.warehouse();
    }

    default TaskModuleExecutor settleEmptyBoxes(TaskExecutionContext context) {
        throw new IllegalStateException("当前环境不支持空盒仓库归还");
    }

    default TaskModuleExecutor routeClassificationRemainders(TaskExecutionContext context,
            ResourceReference cache, ResourceReference destination, String kind) {
        throw new IllegalStateException("当前环境不支持不可分类和溢出存放");
    }

    default TaskModuleExecutor routeClassificationRemainders(TaskExecutionContext context,
            ResourceReference cache, ResourceReference destination, String kind, boolean pack) {
        if (pack) throw new IllegalStateException("当前环境不支持总溢出打包实验");
        return routeClassificationRemainders(context, cache, destination, kind);
    }

    default TaskModuleExecutor refreshContainerCache(TaskExecutionContext context, TaskStep step) {
        throw new IllegalStateException("当前环境不支持刷新容器缓存");
    }

    default TaskModuleExecutor craftRestock(TaskExecutionContext context,
            dev.stowling.v2.model.CraftRestockConfig config,
            java.util.function.Consumer<dev.stowling.v2.model.CraftRestockResult> save) {
        throw new IllegalStateException("当前环境不支持自动合成补货");
    }

    default TaskModuleExecutor classifyItems(TaskExecutionContext context, TaskStep step) {
        throw new IllegalStateException("当前环境不支持独立分类");
    }

    default TaskModuleExecutor collectMaterials(TaskExecutionContext context,
            dev.stowling.v2.model.TaskStep step) {
        throw new IllegalStateException("当前环境不支持从仓库收集投影材料");
    }

    default TaskModuleExecutor cleanup(TaskExecutionContext context, boolean overflowEnabled) {
        return cleanup(context);
    }

    default TaskModuleExecutor cleanup(TaskExecutionContext context, TaskCleanupRouting routing) {
        if (routing.overflowDestination() != null || routing.robotWarehouse() != null) {
            throw new IllegalStateException("当前环境不支持任务指定的收尾溢出位置");
        }
        return cleanup(context, routing.legacyOverflowEnabled());
    }

    default TaskModuleExecutor overflow(TaskExecutionContext context,
            RegionDefinition cacheRegion) {
        throw new IllegalStateException("当前环境不支持溢出打包");
    }

    default TaskModuleExecutor robotWarehouse(TaskExecutionContext context,
            RegionDefinition cacheRegion) {
        throw new IllegalStateException("当前环境不支持机器人仓库");
    }

    default TaskModuleExecutor robotWarehouse(TaskExecutionContext context,
            RegionDefinition cacheRegion, ResourceReference destination) {
        if (destination != null) throw new IllegalStateException("当前环境不支持指定仓库位置");
        return robotWarehouse(context, cacheRegion);
    }

    default TaskModuleExecutor robotWarehouseForCache(TaskExecutionContext context,
            ResourceReference cache, ResourceReference destination) {
        var region = cache == null ? null : ResourceReferenceSupport.region(context, cache);
        return robotWarehouse(context, region, destination);
    }

    default TaskModuleExecutor robotWarehouseForCache(TaskExecutionContext context,
            ResourceReference cache, ResourceReference destination, boolean mixedBoxes) {
        if (!mixedBoxes) throw new IllegalStateException("当前环境不支持机器人仓库纯盒储存");
        return robotWarehouseForCache(context, cache, destination);
    }

    default boolean hasCacheInspection(TaskExecutionContext context, ContainerTarget target) {
        return context.workspace().cacheContents(target).isPresent();
    }

    default TaskModuleExecutor scanCacheContents(TaskExecutionContext context,
            List<ContainerTarget> containers) {
        throw new IllegalStateException("当前环境不支持缓存库存盘点");
    }

    default TaskModuleExecutor storeCacheIntake(TaskExecutionContext context,
            List<ContainerTarget> containers, boolean pack) {
        throw new IllegalStateException("当前环境不支持缓存投料打包");
    }

    default Set<String> unstackableItems(TaskExecutionContext context, ContainerTarget cache) {
        throw new IllegalStateException("当前环境不支持读取物品堆叠上限");
    }

    default Set<String> carriedUnstackableItems(TaskExecutionContext context) {
        return Set.of();
    }

    default Comparator<ContainerTarget> storageOrder(Map<String, Integer> items) {
        return (first, second) -> 0;
    }

    default Comparator<ContainerTarget> pickupCacheOrder() {
        return storageOrder(Map.of());
    }

    default WarehouseModule warehouseManagement(TaskExecutionContext context) {
        throw new UnsupportedOperationException("当前环境未提供仓库存取");
    }

    /** Supplies the generic storage-policy inspection used while selecting organization targets. */
    default WarehouseModule.OrganizationInspector organizationInspector(TaskExecutionContext context) {
        throw new UnsupportedOperationException("当前环境未提供整理状态检查");
    }

    /** A read-only warehouse selection passed to the generic organization business module. */
    record OrganizationRequest(List<ContainerTarget> route,
            List<ContainerTarget> overflow, List<ContainerTarget> emptyBoxes,
            ResourceReference overflowRef, ResourceReference emptyBoxRef, boolean allowBorrowEmptyBoxes,
            Set<dev.stowling.domain.BlockPosition> protectedPositions) {
        public OrganizationRequest {
            route = List.copyOf(route);
            overflow = List.copyOf(overflow);
            emptyBoxes = List.copyOf(emptyBoxes);
            protectedPositions = Set.copyOf(protectedPositions);
        }
    }

    default TaskModuleExecutor organize(TaskExecutionContext context, OrganizationRequest request) {
        return organize(context, request.route(), request.overflow(), request.emptyBoxes(),
                request.overflowRef(), request.emptyBoxRef(), request.allowBorrowEmptyBoxes(),
                request.protectedPositions());
    }

    /** Compatibility entry point for storage automation implementations that predate route checks. */
    default TaskModuleExecutor organize(TaskExecutionContext context, List<ContainerTarget> targets,
            List<ContainerTarget> overflow, List<ContainerTarget> emptyBoxes,
            ResourceReference overflowRef, ResourceReference emptyBoxRef, boolean allowBorrowEmptyBoxes,
            Set<dev.stowling.domain.BlockPosition> protectedPositions) {
        return WarehouseVisit.declined("当前环境未提供容器整理");
    }

    default TaskModuleExecutor restoreQuota(TaskExecutionContext context, ContainerTarget target,
            List<ContainerTarget> overflow, List<ContainerTarget> emptyBoxes) {
        return WarehouseVisit.declined("当前环境无法腾出预留格");
    }

    /** Optional loose cargo for the freed slots. Credit only the net confirmed deposit. */
    record QuotaDelivery(String item, int count, int stackLimit, java.util.function.IntConsumer settled) {
        public QuotaDelivery {
            if (item == null || item.isBlank() || dev.stowling.automation.ItemIdentity.isBox(item)
                    || count <= 0 || stackLimit <= 0 || settled == null) {
                throw new IllegalArgumentException("需要有效的待存散货和确认方式");
            }
        }
    }

    default TaskModuleExecutor restoreQuota(TaskExecutionContext context, ContainerTarget target,
            List<ContainerTarget> overflow, List<ContainerTarget> emptyBoxes, QuotaDelivery delivery) {
        return restoreQuota(context, target, overflow, emptyBoxes);
    }

    record WithdrawalRequest(ContainerTarget target, Set<String> matchingItemIds, boolean classificationBatch,
            Set<String> fullBoxCategories, boolean skipFailedSource) {
        public WithdrawalRequest {
            matchingItemIds = Set.copyOf(matchingItemIds);
            fullBoxCategories = Set.copyOf(fullBoxCategories);
        }
    }

    record WithdrawalBatchResult(boolean hasCargo, boolean cacheHasMore) {}

    default TaskModuleExecutor withdrawItems(TaskExecutionContext context, WithdrawalRequest request,
            Consumer<WithdrawalBatchResult> settled) {
        return new WarehouseWithdrawal(context, request, java.util.Optional::empty, settled);
    }

    default boolean cleanupEnabled() {
        return false;
    }

    default java.util.List<ContainerTarget> temporaryContainers() {
        return java.util.List.of();
    }

    default java.util.List<ContainerTarget> recoveryContainers(TaskExecutionContext context) {
        return temporaryContainers();
    }

    default List<ContainerTarget> partialBoxSources(TaskExecutionContext context,
            List<ContainerTarget> targets) {
        return List.of();
    }

    default boolean hasTemporaryResources(UUID owner) {
        return false;
    }

    default void adoptTemporaryResources(UUID previousOwner, UUID nextOwner) {
    }

    /** Releases tracking after the user takes responsibility for the temporary resources. */
    default void releaseTemporaryResources(UUID owner) {
    }

    default boolean isRecoveryDrop(DroppedItem item) {
        return false;
    }

    default boolean receivedPickup(PickupReceipt receipt) {
        return false;
    }
}
