package dev.stowling.client.automation;

import dev.stowling.automation.ContainerInspectionPort;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferPort;
import dev.stowling.automation.ContainerWithdrawalPort;
import dev.stowling.automation.NavigationPort;
import dev.stowling.client.automation.MinecraftStorageAccess.Operation;
import dev.stowling.client.interaction.ClientActionScheduler;
import dev.stowling.v2.runtime.modules.CountedWithdrawal;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;

/** Entry point for world container requests. Each operation owns its visit and confirmations. */
public final class MinecraftContainerModule {
    interface StorageRequest extends dev.stowling.v2.runtime.modules.WarehouseDepositRange.Visit {
        ContainerTarget target();
        List<ItemStack> contents();
        boolean hasFinalObservation();
        Map<String, Integer> transferred();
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

    public ContainerTransferPort deposits(ClientActionScheduler scheduler, NavigationPort navigation) {
        return new MinecraftContainerTransferPort(minecraft, scheduler, navigation);
    }

    public ContainerWithdrawalPort withdrawals(ClientActionScheduler scheduler, NavigationPort navigation) {
        return new MinecraftContainerWithdrawalPort(minecraft, scheduler, navigation);
    }

    public ContainerInspectionPort inspections(ClientActionScheduler scheduler, NavigationPort navigation) {
        return new MinecraftContainerInspectionPort(minecraft, scheduler, navigation);
    }

    StorageRequest withdrawUpTo(TaskExecutionContext context, ContainerTarget target,
            CountedWithdrawal request, java.util.function.Consumer<CountedWithdrawal.Receipt> settled) {
        var slots = new CountedWithdrawalSlots(request, settled);
        return new MinecraftStorageAccess(minecraft, context, target, Map.of(request.itemId(), request.count()),
                Operation.WITHDRAW, null, null, null, null, slots);
    }

    MinecraftContainerSnapshot snapshot(NavigationPort navigation, ContainerTarget target, boolean avoidDroppedItems) {
        var visit = new MinecraftContainerVisit(minecraft, navigation, target, avoidDroppedItems, false, false);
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
            var operation = withdraw ? Operation.WITHDRAW : Operation.DEPOSIT;
            return request(target, items, operation, null, null, session);
        }

        StorageRequest collect(ContainerTarget target, Function<List<ItemStack>, Map<String, Integer>> plan) {
            return request(target, Map.of(), Operation.WITHDRAW, plan, null, null);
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
            var operation = withdraw ? Operation.WITHDRAW : Operation.DEPOSIT;
            return request(target, Map.of(key, 1), operation, null, onConfirmed, null);
        }

        ExchangeRequest exchangeEmptyBox(ContainerTarget supply,
                java.util.function.Consumer<ExchangeSettlement> onSettlement) {
            var visit = new MinecraftContainerVisit(minecraft, context.navigation(), supply,
                    false, context.workspace().classificationTask());
            return new MinecraftEmptyBoxExchange(minecraft, context, visit, onSettlement);
        }

        private StorageRequest request(ContainerTarget target, Map<String, Integer> items,
                Operation operation, Function<List<ItemStack>, Map<String, Integer>> plan,
                Runnable warehouseConfirmation, MinecraftStorageSession session) {
            return new MinecraftStorageAccess(minecraft, context, target, items, operation,
                    plan, confirmed.apply(target), warehouseConfirmation, session, null);
        }
    }
}
