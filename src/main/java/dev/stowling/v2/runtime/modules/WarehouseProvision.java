package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.WithdrawalPlacement;
import dev.stowling.backpack.BackpackModule;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.function.Consumer;

/** Provision into the permitted slots and release the exact confirmed stacks from cargo accounting. */
final class WarehouseProvision {
    private WarehouseProvision() {}

    static int quantity(BackpackModule.Contents pack, String item, int limit, int maximum,
            WithdrawalPlacement placement) {
        int room = placement == WithdrawalPlacement.CARGO ? pack.cargoRemainingCapacity(item, limit)
                : pack.remainingCapacity(item, limit);
        return Math.min(maximum, room);
    }

    static boolean reserve(TaskExecutionContext context, String item, int received, Consumer<Integer> lock) {
        var inventory = context.inventory();
        var observed = inventory.observe();
        if (observed.isEmpty() || inventory.backpackContents().isEmpty()) {
            return false;
        }
        var acquired = context.workspace().managedItems();
        var slots = new ArrayList<Integer>();
        var found = new HashMap<String, Integer>();
        for (var slot : observed.get().snapshot().slots()) {
            if (slot.count() > 0 && item.equals(ItemIdentity.base(slot.key())) && acquired.containsKey(slot.key())) {
                slots.add(slot.index());
                found.merge(slot.key(), slot.count(), Integer::sum);
            }
        }
        if (found.values().stream().mapToInt(Integer::intValue).sum() != received
                || !acquired.entrySet().containsAll(found.entrySet())) {
            return false;
        }
        slots.forEach(lock);
        found.forEach(context.workspace()::consumeManaged);
        return true;
    }
}
