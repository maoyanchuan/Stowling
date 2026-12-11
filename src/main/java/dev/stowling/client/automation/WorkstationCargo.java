package dev.stowling.client.automation;

import dev.stowling.client.automation.WorkstationSyncObserver.Snapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/** Explicit destinations for a carried stack, based on one authoritative menu snapshot. */
final class WorkstationCargo {
    record Placement(int slot, int amount) {}

    private final List<Placement> rooms = new ArrayList<>();
    private final List<Integer> unlocked = new ArrayList<>();
    private final ItemStack product;
    private int capacity;

    WorkstationCargo(AbstractContainerMenu menu, Inventory inventory, Set<Integer> locks,
            Snapshot before, ItemStack product) {
        this.product = product;
        List<Placement> empty = new ArrayList<>();
        for (Slot slot : menu.slots) {
            if (!available(slot, inventory, locks, 9)) continue;
            unlocked.add(slot.index);
            var stack = before.slots().get(slot.index);
            if (!slot.mayPlace(product) || !stack.isEmpty()
                    && !ItemStack.isSameItemSameComponents(stack, product)) continue;
            int room = slot.getMaxStackSize(product) - stack.getCount();
            if (room > 0) {
                (stack.isEmpty() ? empty : rooms).add(new Placement(slot.index, room));
                capacity += room;
            }
        }
        rooms.addAll(empty);
    }

    static boolean available(Slot slot, Inventory inventory, Set<Integer> locks, int first) {
        int index = slot.getContainerSlot();
        return slot.container == inventory && index >= first && index < 36 && !locks.contains(index);
    }

    int capacity() {
        return capacity;
    }

    int count(Snapshot state) {
        int total = 0;
        for (int slot : unlocked) {
            var stack = state.slots().get(slot);
            if (ItemStack.isSameItemSameComponents(stack, product)) total += stack.getCount();
        }
        return total;
    }

    List<Placement> placements(int amount) {
        if (amount > capacity) throw new IllegalArgumentException("成品超过主背包容量");
        List<Placement> result = new ArrayList<>();
        for (var room : rooms) {
            if (amount == 0) break;
            int moved = Math.min(amount, room.amount());
            result.add(new Placement(room.slot(), moved));
            amount -= moved;
        }
        return result;
    }
}
