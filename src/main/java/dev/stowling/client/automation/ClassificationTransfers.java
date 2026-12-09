package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.WithdrawalPlacement;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.WarehouseAccess;
import dev.stowling.v2.runtime.modules.WarehouseDepositRange;
import dev.stowling.v2.runtime.modules.WarehouseVisit;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/** Exact physical requests. Only the warehouse receipt changes the inventory accounts. */
final class ClassificationTransfers {
    private final TaskExecutionContext context;
    private final MinecraftContainerModule.Storage requests;

    ClassificationTransfers(TaskExecutionContext context, MinecraftContainerModule containers) {
        this.context = context;
        requests = containers.storage(context, target -> {
            var accounting = new WarehouseAccess(context, target);
            return (withdraw, cumulative) -> {
                if (withdraw) accounting.withdraw(cumulative, Map.of());
                else accounting.deposit("managed", cumulative, false);
            };
        });
    }

    MinecraftContainerModule.StorageRequest withdrawal(ContainerTarget target, Map<String, Integer> items) {
        return withdrawal(target, items, WithdrawalPlacement.CARGO);
    }

    MinecraftContainerModule.StorageRequest withdrawal(ContainerTarget target, Map<String, Integer> items,
            WithdrawalPlacement placement) {
        return requests.transfer(target, items, true, null, placement);
    }

    WarehouseVisit visit(MinecraftContainerModule.StorageRequest request) {
        return new WarehouseVisit(context.navigation(), request.target(), () ->
                MinecraftWarehouseManagement.observeRequest(context.workspace().warehouse(), request, null));
    }

    void observe(MinecraftContainerModule.StorageRequest request, TaskModuleResult result) {
        var stock = context.workspace().warehouse();
        if (!result.unconfirmed().isEmpty()) stock.forget(request.target());
        else if (request.hasFinalObservation()) stock.observe(request.target(), CacheSnapshot.from(request.contents()));
    }

    WarehouseDepositRange<MinecraftContainerModule.StorageRequest> deposit(List<ContainerTarget> targets,
            Map<String, Integer> items, BiConsumer<MinecraftContainerModule.StorageRequest, TaskModuleResult> settled) {
        return new WarehouseDepositRange<>(context.navigation(), targets, items, true,
                (target, remaining) -> requests.transfer(target, remaining, false, null),
                (request, result) -> {
                    observe(request, result);
                    settled.accept(request, result);
                });
    }

    static boolean pending(TaskModuleResult result) {
        return result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING;
    }
}
