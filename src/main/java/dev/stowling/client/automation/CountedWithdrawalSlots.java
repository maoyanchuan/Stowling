package dev.stowling.client.automation;

import dev.stowling.v2.runtime.modules.CountedWithdrawal;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;

/** Confirms a destination slot against the same server snapshot as the single-box transfer. */
final class CountedWithdrawalSlots {
    final CountedWithdrawal request;
    private final Consumer<CountedWithdrawal.Receipt> settled;
    private final Set<Integer> received = new LinkedHashSet<>();
    private int slot;
    private int inventoryIndex;
    private int beforeSlot;

    CountedWithdrawalSlots(CountedWithdrawal request, Consumer<CountedWithdrawal.Receipt> settled) {
        this.request = request;
        this.settled = settled;
    }

    boolean matches(ItemStack stack) {
        return !stack.isEmpty() && request.itemId().equals(MinecraftItemIdentity.base(stack))
                && (!request.edibleOnly() || stack.has(DataComponents.FOOD));
    }

    void begin(AbstractContainerMenu menu, int destination, String key) {
        slot = destination;
        inventoryIndex = MinecraftContainerInteractions.inventoryIndex(menu, slot);
        beforeSlot = MinecraftContainerInteractions.serverCount(menu, List.of(slot), key);
    }

    StorageTransferBatchConfirmation.Interrupted settlement(AbstractContainerMenu menu, String key, int sent,
            ContainerItemCounts before, ContainerItemCounts now, boolean finalReply) {
        int landed = MinecraftContainerInteractions.serverCount(menu, List.of(slot), key) - beforeSlot;
        return settleDestination(key, sent, before, now, landed,
                MinecraftContainerInteractions.serverCursorEmpty(menu), finalReply);
    }

    static StorageTransferBatchConfirmation.Interrupted settleDestination(String key, int sent,
            ContainerItemCounts before, ContainerItemCounts now, int landed,
            boolean cursorEmpty, boolean finalReply) {
        var movement = before.confirmedWithdrawal(now, sent);
        boolean verified = cursorEmpty && movement.isPresent() && movement.getAsInt() == landed;
        int accepted = verified ? landed : 0;
        return new StorageTransferBatchConfirmation.Interrupted(
                accepted > 0 ? Map.of(key, accepted) : Map.of(),
                accepted < sent && !(verified && finalReply) ? Map.of(key, sent - accepted) : Map.of());
    }

    void confirmSlot() {
        received.add(inventoryIndex);
    }

    void finish(Map<String, Integer> confirmed, int remaining, Map<String, Integer> unconfirmed) {
        settled.accept(new CountedWithdrawal.Receipt(confirmed, received, remaining, unconfirmed));
    }
}
