package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferResult;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.automation.ContainerWithdrawalResult;
import dev.stowling.automation.FoodConsumptionResult;
import dev.stowling.domain.BlockPosition;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Settlement of a single physical visit, including results repeated on reopen or stop. */
public final class WarehouseAccess {
    private final TaskExecutionContext context;
    private final ContainerTarget target;
    private final WarehouseStock stock;
    private final BlockPosition position;
    private final WarehouseStock.Transfer deposits;
    private final WarehouseStock.Transfer withdrawals;

    public WarehouseAccess(TaskExecutionContext context, ContainerTarget target) {
        this.context = context;
        this.target = target;
        stock = context.workspace().warehouse();
        position = stock.position(target);
        deposits = stock.begin(position, false);
        withdrawals = stock.begin(position, true);
    }

    enum DepositMode { ORDINARY, COLLECTED_CACHE, PICKUP_CACHE }

    ContainerTransferResult startDeposit(String source, Map<String, Integer> items,
            DepositMode mode, boolean openHandOption) {
        var port = context.containerTransfers();
        var result = switch (mode) {
            case ORDINARY -> port.startDeposit(target, items, context.workspace().classificationTask(), openHandOption);
            case COLLECTED_CACHE -> port.startCollectedCacheDeposit(target, items, openHandOption);
            case PICKUP_CACHE -> port.startPickupCacheDeposit(target, items, openHandOption);
        };
        return settleDeposit(source, result);
    }

    ContainerTransferResult pollDeposit(String source) {
        return settleDeposit(source, context.containerTransfers().pollDeposit());
    }

    ContainerWithdrawalResult startWithdrawal(Set<String> matching) {
        return settleWithdrawal(context.containerWithdrawals().startWithdrawal(target, matching));
    }

    ContainerWithdrawalResult startBatch(Set<String> selected, Set<String> fullBoxes, List<String> order,
            int stackLimit, boolean tightApproach) {
        return settleWithdrawal(context.containerWithdrawals().startClassificationBatch(target, selected, fullBoxes,
                order, stackLimit, tightApproach, context.workspace().classificationTask()));
    }

    ContainerWithdrawalResult pollWithdrawal() {
        return settleWithdrawal(context.containerWithdrawals().pollWithdrawal());
    }

    private ContainerWithdrawalResult settleWithdrawal(ContainerWithdrawalResult result) {
        if (result.state() != ContainerTransferState.PENDING) {
            withdraw(result.withdrawn(), result.unconfirmed());
            result.observedStock().ifPresent(items -> stock.observe(target, items));
        }
        return result;
    }

    FoodConsumptionResult startFood(String item, boolean reserve, Integer count) {
        var port = context.foodConsumption();
        var result = count == null ? port.startAcquiringFood(target, item, reserve)
                : port.startAcquiringFood(target, item, reserve, count);
        return settleFood(result, reserve);
    }

    void stopFoodAfterBatch() {
        context.foodConsumption().stopAcquiringAfterBatch();
    }

    FoodConsumptionResult pollFood(boolean reserve) {
        return settleFood(context.foodConsumption().pollAcquiringFood(), reserve);
    }

    private ContainerTransferResult settleDeposit(String source, ContainerTransferResult result) {
        if (result.state() == ContainerTransferState.PENDING) return result;
        deposit(source, result.transferred(), true);
        if (result.unconfirmed().isEmpty()) result.observedStock().ifPresent(items -> stock.observe(target, items));
        else stock.forget(target);
        return result;
    }

    public Map<String, Integer> deposit(String source, Map<String, Integer> cumulative, boolean delivery) {
        var moved = deposits.settle(cumulative);
        if (!moved.isEmpty()) {
            context.workspace().consumeDeposit(source, moved, Map.of());
            if (delivery) context.workspace().progress().recordDelivery(position, moved);
        }
        return moved;
    }

    public Map<String, Integer> withdraw(Map<String, Integer> cumulative, Map<String, Integer> unconfirmed) {
        var moved = withdrawals.settle(cumulative);
        context.inventory().recordWithdrawn(context.workspace().inventoryAccount(), moved);
        if (!unconfirmed.isEmpty()) stock.forget(target);
        return moved;
    }

    private FoodConsumptionResult settleFood(FoodConsumptionResult result, boolean reserve) {
        if (result.state() == ContainerTransferState.PENDING) return result;
        var moved = withdrawals.settle(result.items());
        if (reserve) context.inventory().reserveAcquiredFood(result.acquiredSlots());
        else moved.forEach(context.workspace()::recordManagedAcquired);
        if (!result.unconfirmed().isEmpty()) stock.forget(target);
        return result;
    }
}
