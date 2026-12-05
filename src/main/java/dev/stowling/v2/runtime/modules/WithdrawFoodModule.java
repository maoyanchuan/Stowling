package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.automation.FoodConsumptionResult;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.TaskStep;

final class WithdrawFoodModule implements TaskModuleExecutor {
    private final TaskExecutionContext context;
    private final ContainerTarget target;
    private final String foodItemId;
    private final boolean reserveFood;
    private final Integer refillCount;
    private boolean started;
    private boolean inFlight;
    private boolean stopAfterBatch;
    private WarehouseAccess visit;

    WithdrawFoodModule(TaskExecutionContext context, TaskStep step) {
        this.context = context;
        ResourceReference reference = ResourceReferenceSupport.reference(
                step,
                TaskModuleIds.TARGET_REF,
                ResourceType.COORDINATE,
                TaskModuleIds.COORDINATE_ID
        );
        CoordinatePoint coordinate = ResourceReferenceSupport.coordinate(
                context,
                reference
        );
        this.target = new ContainerTarget(
                new BlockPosition(
                        coordinate.x(),
                        coordinate.y(),
                        coordinate.z()
                ),
                "food-container"
        );
        this.foodItemId = ResourceReferenceSupport.parameter(
                step,
                TaskModuleIds.FOOD_ITEM_ID
        );
        reserveFood = Boolean.parseBoolean(step.parameters().get(TaskModuleIds.RESERVE_FOOD));
        String count = step.parameters().get(TaskModuleIds.REFILL_COUNT);
        refillCount = count == null ? null : Integer.valueOf(count);
    }

    @Override
    public TaskModuleResult start() {
        if (started) {
            return tick();
        }
        started = true;
        visit = new WarehouseAccess(context, target);
        inFlight = true;
        return handle(visit.startFood(foodItemId, reserveFood, refillCount));
    }

    @Override
    public TaskModuleResult tick() {
        if (!started) {
            return start();
        }
        if (!inFlight) {
            return TaskModuleResult.succeeded("食物获取已完成");
        }
        if (stopAfterBatch) {
            visit.stopFoodAfterBatch();
            stopAfterBatch = false;
        }
        return handle(visit.pollFood(reserveFood));
    }

    @Override
    public void requestStop() {
        stopAfterBatch = inFlight && context.workspace().cleanupPolicy().storageExperiments().stopFoodAfterBatch();
    }

    @Override
    public boolean safeToStop() {
        return !inFlight;
    }

    @Override
    public void cancel() {
        if (inFlight) {
            context.foodConsumption().cancelAcquiringFood();
        }
        inFlight = false;
    }

    private TaskModuleResult handle(FoodConsumptionResult result) {
        if (result.state() == ContainerTransferState.PENDING) {
            return TaskModuleResult.waiting(result.message());
        }
        inFlight = false;
        if (!result.unconfirmed().isEmpty()) return TaskModuleResult.unconfirmed(result.message(), result.unconfirmed());
        return result.state() == ContainerTransferState.FAILED
                ? TaskModuleResult.failed(result.message())
                : TaskModuleResult.succeeded(result.message());
    }
}
