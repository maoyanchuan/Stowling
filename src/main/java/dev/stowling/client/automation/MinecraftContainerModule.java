package dev.stowling.client.automation;

import dev.stowling.automation.ContainerInspectionPort;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferPort;
import dev.stowling.automation.ContainerWithdrawalPort;
import dev.stowling.automation.NavigationPort;
import dev.stowling.client.automation.MinecraftStorageAccess.Operation;
import dev.stowling.client.interaction.ClientActionScheduler;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;

/** Entry point for world container requests. Each operation owns its visit and confirmations. */
public final class MinecraftContainerModule {
    interface StorageRequest extends TaskModuleExecutor {
        ContainerTarget target();
        List<ItemStack> contents();
        Map<String, Integer> transferred();
        Map<String, Integer> remaining();
    }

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

    MinecraftContainerFoodAccess food(ClientActionScheduler scheduler) {
        return new MinecraftContainerFoodAccess(minecraft, scheduler);
    }

    MinecraftStorageSession storageSession() {
        return new MinecraftStorageSession(minecraft);
    }

    @FunctionalInterface
    interface StorageConfirmation {
        void accept(ContainerTarget target, boolean withdraw, Map<String, Integer> items);
    }

    Storage storage(TaskExecutionContext context, StorageConfirmation confirmed) {
        return new Storage(context, confirmed);
    }

    final class Storage {
        private final TaskExecutionContext context;
        private final StorageConfirmation confirmed;

        private Storage(TaskExecutionContext context, StorageConfirmation confirmed) {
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
                java.util.function.BiConsumer<Map<String, Integer>, Map<String, Integer>> onSettlement) {
            return new MinecraftEmptyBoxExchange(minecraft, context, supply, onSettlement);
        }

        private StorageRequest request(ContainerTarget target, Map<String, Integer> items,
                Operation operation, Function<List<ItemStack>, Map<String, Integer>> plan,
                Runnable warehouseConfirmation, MinecraftStorageSession session) {
            return new MinecraftStorageAccess(minecraft, context, target, items, operation,
                    plan, confirmed, warehouseConfirmation, session);
        }
    }
}
