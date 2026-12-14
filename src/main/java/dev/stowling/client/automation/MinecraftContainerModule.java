package dev.stowling.client.automation;

import dev.stowling.v2.runtime.modules.ContainerTransferVisit;
import dev.stowling.v2.model.ContainerInteraction;
import dev.stowling.automation.ContainerInspectionPort;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferPort;
import dev.stowling.automation.ContainerWithdrawalPort;
import dev.stowling.automation.WithdrawalPlacement;
import dev.stowling.client.automation.MinecraftStorageAccess.Operation;
import dev.stowling.client.interaction.ClientActionScheduler;
import dev.stowling.v2.runtime.modules.CountedWithdrawal;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;

/** Entry point for world container requests. Each operation owns its visit and confirmations. */
public final class MinecraftContainerModule {
    interface StorageRequest extends ContainerTransferVisit {
        default void useTargetLayout() {}
        List<ItemStack> contents();
        boolean hasFinalObservation();
        Map<String, Integer> remaining();
    }

    record ExchangeSettlement(dev.stowling.automation.ContainerTransferResult deposit,
            dev.stowling.automation.ContainerTransferResult withdrawal) {}

    interface ExchangeRequest extends TaskModuleExecutor {
        ItemStack box();
    }

    private final Minecraft minecraft;

    public MinecraftContainerModule(Minecraft minecraft) {
        this.minecraft = minecraft;
    }

    public TaskModuleExecutor rearrange(ContainerTarget target,
            Function<List<ItemStack>, Optional<ContainerSlotMove>> next) {
        return new MinecraftContainerRearrangement(minecraft, target, next);
    }

    public ContainerTransferPort deposits(ClientActionScheduler scheduler) {
        return new MinecraftContainerTransferPort(minecraft, scheduler);
    }

    public ContainerWithdrawalPort withdrawals(ClientActionScheduler scheduler) {
        return new MinecraftContainerWithdrawalPort(minecraft, scheduler);
    }

    public ContainerInspectionPort inspections(ClientActionScheduler scheduler) {
        return new MinecraftContainerInspectionPort(minecraft, scheduler);
    }

    StorageRequest interact(TaskExecutionContext context, ContainerTarget target,
            ContainerInteraction request, WithdrawalPlacement placement) {
        return interact(context, target, new ContainerInteraction(request.operation(), request.target(),
                request.itemId(), request.count(), placement));
    }

    StorageRequest interact(TaskExecutionContext context, ContainerTarget target,
            ContainerInteraction request) {
        Operation operation = switch (request.operation()) {
            case OPEN -> Operation.READ;
            case DEPOSIT -> Operation.DEPOSIT;
            case WITHDRAW -> Operation.withdraw(request.placement());
        };
        var items = operation == Operation.READ ? Map.<String, Integer>of() : Map.of(request.itemId(), request.count());
        return new MinecraftStorageAccess(minecraft, context, target, items, operation,
                null, null, null, null, null, request);
    }

    StorageRequest withdrawUpTo(TaskExecutionContext context, ContainerTarget target,
            CountedWithdrawal request, WithdrawalPlacement placement, Consumer<CountedWithdrawal.Receipt> settled) {
        return withdrawUpTo(context, target, new CountedWithdrawal(request.itemId(), request.count(),
                request.edibleOnly(), request.stopAfterBatch(), placement), settled);
    }

    StorageRequest withdrawUpTo(TaskExecutionContext context, ContainerTarget target,
            CountedWithdrawal request, Consumer<CountedWithdrawal.Receipt> settled) {
        var slots = new CountedWithdrawalSlots(request, settled);
        return new MinecraftStorageAccess(minecraft, context, target, Map.of(request.itemId(), request.count()),
                Operation.withdraw(request.placement()), null, null, null, null, slots, null);
    }

    MinecraftContainerSnapshot snapshot(ContainerTarget target, boolean avoidDroppedItems) {
        var visit = new MinecraftContainerVisit(minecraft, target);
        return new MinecraftContainerSnapshot(visit, storageSession(), target,
                () -> !avoidDroppedItems || MinecraftPickupSafety.safe(minecraft.player.getBoundingBox(),
                        MinecraftPickupSafety.hazards(minecraft.player, target.position())));
    }

    MinecraftStorageSession storageSession() {
        return new MinecraftStorageSession(minecraft);
    }

    @FunctionalInterface
    interface StorageConfirmation {
        void accept(boolean withdraw, Map<String, Integer> cumulative);
    }

    Storage storage(TaskExecutionContext context, Function<ContainerTarget, StorageConfirmation> confirmed) {
        return new Storage(context, confirmed);
    }

    final class Storage {
        private final TaskExecutionContext context;
        private final Function<ContainerTarget, StorageConfirmation> confirmed;

        private Storage(TaskExecutionContext context, Function<ContainerTarget, StorageConfirmation> confirmed) {
            this.context = context;
            this.confirmed = confirmed;
        }

        StorageRequest read(ContainerTarget target, MinecraftStorageSession session) {
            return request(target, Map.of(), Operation.READ, null, null, session);
        }

        StorageRequest transfer(ContainerTarget target, Map<String, Integer> items, boolean withdraw,
                MinecraftStorageSession session) {
            return transfer(target, items, withdraw, session, WithdrawalPlacement.CARGO);
        }

        StorageRequest transfer(ContainerTarget target, Map<String, Integer> items, boolean withdraw,
                MinecraftStorageSession session, WithdrawalPlacement placement) {
            var operation = withdraw ? Operation.withdraw(placement) : Operation.DEPOSIT;
            return request(target, items, operation, null, null, session);
        }

        StorageRequest depositInOrder(ContainerTarget target, Map<String, Integer> items) {
            var request = transfer(target, items, false, null);
            if (target.storagePolicy().ordered()) request.useTargetLayout();
            return request;
        }

        StorageRequest collect(ContainerTarget target, Function<List<ItemStack>, Map<String, Integer>> plan) {
            return collect(target, plan, WithdrawalPlacement.CARGO);
        }

        StorageRequest collect(ContainerTarget target, Function<List<ItemStack>, Map<String, Integer>> plan,
                WithdrawalPlacement placement) {
            return request(target, Map.of(), Operation.withdraw(placement), plan, null, null);
        }

        StorageRequest withdrawEmptyBox(ContainerTarget supply, String key) {
            return request(supply, Map.of(key, 1), Operation.EMPTY_BOX_SUPPLY, null, null, null);
        }

        StorageRequest returnEmptyBoxes(ContainerTarget target, Map<String, Integer> items) {
            if (items.entrySet().stream().anyMatch(entry -> !context.workspace().isEmptyBox(entry.getKey())
                    || entry.getValue() <= 0)) {
                throw new IllegalArgumentException("空盒归还只能存入空潜影盒");
            }
            return request(target, items, Operation.EMPTY_BOX_RETURN, null, null, null);
        }

        StorageRequest warehouseBox(ContainerTarget target, String key, boolean withdraw, Runnable onConfirmed) {
            return warehouseBox(target, key, withdraw, WithdrawalPlacement.HOTBAR_FIRST, onConfirmed);
        }

        StorageRequest warehouseBox(ContainerTarget target, String key, boolean withdraw,
                WithdrawalPlacement placement, Runnable onConfirmed) {
            var operation = withdraw ? Operation.withdraw(placement) : Operation.DEPOSIT;
            return request(target, Map.of(key, 1), operation, null, onConfirmed, null);
        }

        ExchangeRequest exchangeEmptyBox(ContainerTarget supply,
                java.util.function.Consumer<ExchangeSettlement> onSettlement) {
            var visit = new MinecraftContainerVisit(minecraft, supply);
            return new MinecraftEmptyBoxExchange(minecraft, context, visit, onSettlement);
        }

        private StorageRequest request(ContainerTarget target, Map<String, Integer> items,
                Operation operation, Function<List<ItemStack>, Map<String, Integer>> plan,
                Runnable warehouseConfirmation, MinecraftStorageSession session) {
            return new MinecraftStorageAccess(minecraft, context, target, items, operation,
                    plan, confirmed.apply(target), warehouseConfirmation, session, null, null);
        }
    }
}
