package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.WithdrawalPlacement;
import dev.stowling.v2.model.AutoEatOptions;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.TaskStep;

final class WithdrawFoodModule {
    static TaskModuleExecutor create(TaskExecutionContext context, TaskStep step) {
        ResourceReference reference = ResourceReferenceSupport.reference(
                step,
                TaskModuleIds.TARGET_REF,
                ResourceType.COORDINATE,
                TaskModuleIds.COORDINATE_ID
        );
        var target = ResourceReferenceSupport.coordinateContainer(context, reference, "container");
        String foodItemId = ResourceReferenceSupport.parameter(
                step,
                TaskModuleIds.FOOD_ITEM_ID
        );
        boolean reserveFood = Boolean.parseBoolean(step.parameters().get(TaskModuleIds.RESERVE_FOOD));
        String count = step.parameters().get(TaskModuleIds.REFILL_COUNT);
        int limit = count == null ? (reserveFood ? AutoEatOptions.DEFAULT_REFILL_COUNT : 1)
                : Integer.parseInt(count);
        var request = new CountedWithdrawal(foodItemId, limit, true,
                context.workspace().cleanupPolicy().storageExperiments().stopFoodAfterBatch(),
                WithdrawalPlacement.HOTBAR_FIRST);
        return new WarehouseAccess(context, target).withdrawUpTo(request, reserveFood);
    }
}
