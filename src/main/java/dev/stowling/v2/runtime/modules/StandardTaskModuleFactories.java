package dev.stowling.v2.runtime.modules;

import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ContainerInteraction;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.model.TaskCleanupRouting;
import dev.stowling.v2.tasks.TaskGoal;
import java.util.List;
import java.util.function.BiFunction;

public final class StandardTaskModuleFactories {
    private StandardTaskModuleFactories() {
    }

    public static List<TaskModuleRuntimeFactory> create() {
        return create((id, result) -> { throw new IllegalStateException("当前环境未配置补货结果保存"); });
    }

    public static List<TaskModuleRuntimeFactory> create(java.util.function.BiConsumer<java.util.UUID,
            dev.stowling.v2.model.CraftRestockResult> saveRestock) {
        var factories = new java.util.ArrayList<TaskModuleRuntimeFactory>();
        for (var goal : TaskGoal.values()) {
            factories.add(new GoalBinding(goal, saveRestock));
        }
        factories.addAll(List.of(
                factory(TaskModuleIds.CONTAINER_INTERACTION, (context, step) -> {
                    var request = ContainerInteraction.from(step);
                    var reference = request.target();
                    var target = reference.type() == ResourceType.OUTPUT
                            ? ResourceReferenceSupport.output(context.workspace(), reference)
                            : ResourceReferenceSupport.coordinateContainer(context, reference, "container");
                    return context.storageAutomation().interact(context, target, request);
                }),
                factory(dev.stowling.v2.model.UnstackableZoneRouting.MODULE,
                        UnstackableZoneRemaindersModule::create),
                factory(dev.stowling.v2.model.EmptyBoxWarehousePolicy.SETTLE_MODULE,
                        (context, step) -> context.storageAutomation().settleEmptyBoxes(context)),
                factory("MANAGE_CACHE_INTAKE", ManageCacheIntakeModule::new),
                factory(ConfigValidator.PACK_OVERFLOW, OverflowItemsModule::create),
                factory(ConfigValidator.ROBOT_WAREHOUSE, OverflowItemsModule::create),
                factory(dev.stowling.v2.model.ClassificationRemainderPolicy.MODULE,
                        OverflowItemsModule::create),
                factory("GLOBAL_INVENTORY_CLEANUP",
                        (context, step) -> context.storageAutomation().cleanup(context,
                                TaskCleanupRouting.fromParameters(step.parameters()))),
                factory(TaskModuleIds.RETURN_MANAGED_ITEMS_TO_CACHE,
                        (context, step) -> {
                            String value = step.parameters().get(ConfigValidator.CACHE_LOCATION_REF);
                            if (value == null) value = step.parameters().get(ConfigValidator.REGION_REF);
                            if (value == null || value.isBlank()) {
                                throw new IllegalArgumentException("missing task parameter: "
                                        + ConfigValidator.CACHE_LOCATION_REF);
                            }
                            return context.storageAutomation().returnManagedItems(
                                    context, ResourceReference.parse(value));
                        }),
                factory(
                        TaskModuleIds.COLLECT_DROPPED_ITEMS,
                        (context, step) -> step.parameters()
                                .containsKey(ConfigValidator.CACHE_LOCATION_REF)
                                ? new PickupCacheCycle(context, step)
                                : new CollectDroppedItemsModule(context, step)
                ),
                factory(
                        TaskModuleIds.SCAN_CONTAINERS_IN_REGION,
                        ScanContainersInRegionModule::new
                ),
                factory(
                        TaskModuleIds.RESOLVE_CONTAINER_CATEGORIES,
                        ResolveContainerCategoriesModule::new
                ),
                factory(ConfigValidator.RESOLVE_UNSTACKABLE_STORAGE,
                        ResolveUnstackableStorageModule::new),
                factory(
                        TaskModuleIds.SELECT_CONTAINER,
                        SelectContainerModule::new
                ),
                factory(
                        TaskModuleIds.WITHDRAW_ITEMS,
                        WithdrawItemsModule::create
                ),
                factory(
                        TaskModuleIds.SELECT_STORAGE_TARGET,
                        SelectStorageTargetModule::new
                ),
                factory(
                        TaskModuleIds.DEPOSIT_ITEMS_TO_CONTAINERS,
                        DepositItemsActionModule::new
                ),
                factory(
                        TaskModuleIds.WITHDRAW_FOOD,
                        WithdrawFoodModule::create
                ),
                factory(
                        TaskModuleIds.EAT_FOOD,
                        EatFoodModule::new
                ),
                factory(
                        TaskModuleIds.SCAN_CATEGORY_MARKERS,
                        ScanCategoryMarkersModule::new
                ),
                factory(
                        TaskModuleIds.SELECT_MARKER_CONTAINER,
                        SelectMarkerContainerModule::new
                ),
                factory(
                        TaskModuleIds.READ_CONTAINER,
                        ReadContainerModule::new
                ),
                factory(
                        TaskModuleIds.SAVE_CATEGORY_MARKER_CACHE,
                        SaveCategoryMarkerCacheModule::new
                ),
                factory(
                        TaskModuleIds.ASSERT_NO_MANAGED_ITEMS,
                        AssertNoManagedItemsModule::new
                ),
                factory(
                        TaskModuleIds.ASSERT_PLAYER_INVENTORY_RESTORED,
                        AssertPlayerInventoryRestoredModule::new
                ),
                factory(
                        TaskModuleIds.SYNC_PLAYER_INVENTORY,
                        SyncPlayerInventoryModule::new
                ),
                factory(
                        TaskModuleIds.SYNC_COLLECTED_INVENTORY,
                        SyncPlayerInventoryModule::new
                ),
                factory(
                        TaskModuleIds.WAIT_FOR_DROPPED_ITEMS,
                        WaitForDroppedItemsModule::new
                )
        ));
        return List.copyOf(factories);
    }

    private static TaskModuleRuntimeFactory factory(
            String moduleId,
            BiFunction<TaskExecutionContext, TaskStep, TaskModuleExecutor> creator
    ) {
        for (var goal : TaskGoal.values()) {
            if (goal.name().equals(moduleId)) throw new IllegalArgumentException("任务只能由目标入口注册 " + moduleId);
        }
        return new Factory(moduleId, creator);
    }

    private record Factory(
            String moduleId,
            BiFunction<TaskExecutionContext, TaskStep, TaskModuleExecutor> creator
    ) implements TaskModuleRuntimeFactory {
        @Override
        public TaskModuleExecutor create(
                TaskStep step,
                TaskExecutionContext context
        ) {
            return creator.apply(context, step);
        }
    }
}
